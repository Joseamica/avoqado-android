package com.avoqado.pos.giftcards.data

import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.pos.data.model.CambioDePrecio
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

sealed interface PruebaDeTarjeta {
    data class Codigo(val code: String) : PruebaDeTarjeta { override fun toString() = "Codigo(****)" }
    data class PageToken(val pageToken: String) : PruebaDeTarjeta { override fun toString() = "PageToken(****)" }
    data class Telefono(val proofToken: String, val giftCardId: String) : PruebaDeTarjeta { override fun toString() = "Telefono(****)" }
}
fun PruebaDeTarjeta.aJson(): JsonObject = buildJsonObject {
    when (val prueba = this@aJson) {
        is PruebaDeTarjeta.Codigo -> { put("kind", "CODE"); put("code", prueba.code) }
        is PruebaDeTarjeta.PageToken -> { put("kind", "PAGE_TOKEN"); put("pageToken", prueba.pageToken) }
        is PruebaDeTarjeta.Telefono -> { put("kind", "PHONE_OTP"); put("proofToken", prueba.proofToken); put("giftCardId", prueba.giftCardId) }
    }
}

@Serializable data class VentaPermitida(val sellable: Boolean, val code: String? = null, val message: String? = null, val howToEnable: String? = null, val operationLimit: Double? = null)
/** ¿Estas tarjetas apagadas se pueden prender (plan y llaves)? Lo contesta el servidor: `sale` sólo dice que están apagadas. */
@Serializable data class EstadoParaPrender(val allowed: Boolean, val code: String? = null, val message: String? = null, val howToEnable: String? = null)
@Serializable data class AjustesDeTarjetas(
    val enabled: Boolean, val suggestedAmounts: List<Double>, val minAmount: Double, val maxAmount: Double,
    val validityMonths: Int? = null, val termsVersion: String? = null, val topePorOperacion: Double? = null,
    val llavesConfiguradas: Boolean = false, val sale: VentaPermitida,
    val capacidades: Set<String> = emptySet(), val tieneTarjetas: Boolean = false,
    /** null: ya prendidas, o un servidor que todavía no sabe prenderlas desde el POS. */
    val prender: EstadoParaPrender? = null,
) {
    val vende get() = "ENTREGA" in capacidades
    val porLiga get() = "PAGE_TOKEN" in capacidades
    val porTelefono get() = "TELEFONO" in capacidades
    val filaDeCobro get() = enabled || tieneTarjetas
}
sealed interface EstadoDeAjustes {
    data object Desconocido : EstadoDeAjustes
    data object NoDisponible : EstadoDeAjustes
    data object SinPermiso : EstadoDeAjustes
    data class Disponible(val ajustes: AjustesDeTarjetas) : EstadoDeAjustes
}
@Serializable data class SobreVendido(
    val id: String, val codigo: String? = null, val ultimos4: String, val monto: Double,
    val pageToken: String? = null, val pageUrl: String? = null, val codigoOculto: Boolean = false,
    val deliveryChannel: String, val venceEnMeses: Int? = null, val termsVersion: String? = null, val status: String? = null,
) { override fun toString() = "SobreVendido(****)" }
@Serializable data class VentaDeTarjetas(val orderId: String, val orderNumber: String, val total: Double, val replay: Boolean = false, val status: String? = null, val sobres: List<SobreVendido>)
@Serializable data class TarjetaConsultada(val giftCardId: String, val last4: String, val balance: Double, val status: String, val expiresAt: String? = null, val usable: Boolean, val notUsableReason: String? = null)
data class TarjetaIdentificada(val prueba: PruebaDeTarjeta, val tarjeta: TarjetaConsultada) {
    override fun toString() = "TarjetaIdentificada(****)"
}
@Serializable data class ConsultaDeSaldo(val usableBalance: Double, val cards: List<TarjetaConsultada>)
@Serializable data class Redimido(val giftCardId: String, val last4: String, val amount: Double, val balanceAfter: Double)
/** hz:655766e6:D1: serializable para guardar el aviso «Cobro con saldo recuperado» en el aparato hasta «Entendido». */
@Serializable data class CobroConSaldo(
    val paymentId: String, val orderId: String, val orderNumber: String, val amount: Double, val tipAmount: Double,
    val redeemed: List<Redimido>, val orderRemaining: Double, val orderPaymentStatus: String,
    val receiptAccessKey: String?, val receiptUrl: String?, val replay: Boolean = false,
    val priceChanges: List<CambioDePrecio>? = null,
    /** Tienda híbrida (A1, Codex r1 #2): lo recuperó el resolutor de un cobro de folio; lo que falte se cobra en «Por pagar». No viene del servidor. */
    val deFolio: Boolean = false,
    /** hz:a5bfa5e4:D6: el `externalId` que el SERVIDOR le pone a la cuenta que nace con este cobro (`giftpay:<llave>`); es la base del
     *  folio de su comanda. Lo pone el coordinador al confirmar una cuenta nueva. No viene del servidor. */
    val externalIdDeLaCuenta: String? = null,
)
/** hz:a5bfa5e4:D6: espejo exacto de `llaveDeLaCuentaConSaldo` del SERVIDOR (`pay-new-order`): con él la comanda lleva el folio del servidor. */
fun externalIdDeCuentaConSaldo(llave: String): String = "giftpay:$llave"
/**
 * hz:a5bfa5e4:D6 (plan B, founder 14-dic): una venta de Cobrar que nació de un abono con saldo. Al quedar pagada salen, una vez, su comanda
 * (con el folio del SERVIDOR, `sale:<externalId>`) y su ticket con los productos y todas las formas de pago.
 */
data class CuentaNacidaDeSaldo(val externalId: String, val detalle: com.avoqado.pos.tables.data.OrderDetail)
/**
 * hz:a5bfa5e4:D6: ¿el cobro con saldo dejó algo por cobrar? La respuesta normal trae lo que faltaba AL cobrar. La repetida (`replay`, tras
 * perder la respuesta) trae lo que falta AHORA: si otra caja liquidó mientras tanto dice 0 aunque este cobro sólo abonó (Codex r2 #3). Ahí
 * decide lo cobrado contra lo que costaba la venta, salvo que el SERVIDOR haya cambiado precios (entonces manda su 0). Codex r4 #1: el
 * SERVIDOR da por pagada una venta a la que le falta un centavo; un cobro que la cubre salvo ese centavo no es abono.
 */
fun esAbonoConSaldo(r: CobroConSaldo, cobradoCents: Int, baseDeLaVentaCents: Int): Boolean =
    r.orderRemaining > 0 || (r.replay && r.priceChanges.isNullOrEmpty() && cobradoCents + 1 < baseDeLaVentaCents)
/**
 * hz:a5bfa5e4:D6 (Codex r4 #1): lo que se le dice a la cajera al volver de un abono con saldo. Si la respuesta repetida dice que la venta
 * ya quedó pagada, esta caja no puede saber si la liquidó este cobro u otra caja después: no imprime sola y lo dice.
 */
fun CobroConSaldo.avisoTrasElAbono(): String =
    if (orderPaymentStatus == "PAID") textoDelAbono() + " " + com.avoqado.pos.giftcards.domain.TextosDeTarjetas.RECUPERADO_Y_PAGADA else textoDelAbono()
/** hz:a5bfa5e4:D6 (plan B): «Ya pagó $80.00 con saldo de la tarjeta •••• 1234 (a la tarjeta le quedan $0.00).» */
fun CobroConSaldo.textoDelAbono(): String = redeemed.singleOrNull().let { tarjeta ->
    com.avoqado.pos.giftcards.domain.TextosDeTarjetas.yaPagoConSaldo(kotlin.math.round(amount * 100).toInt(), tarjeta?.last4,
        tarjeta?.let { kotlin.math.round(it.balanceAfter * 100).toInt() })
}
/** La cuenta nació de un abono con saldo si su `externalId` (el del SERVIDOR, o el que guardó esta caja al cobrar) empieza con `giftpay:`. */
fun cuentaNacidaDeSaldo(detalle: com.avoqado.pos.tables.data.OrderDetail, externalIdConocido: String?): CuentaNacidaDeSaldo? =
    (detalle.externalId ?: externalIdConocido)?.takeIf { it.startsWith("giftpay:") }?.let { CuentaNacidaDeSaldo(it, detalle) }
@Serializable data class Cancelacion(val allowed: Boolean, val reason: String? = null, val message: String? = null,
    /** Permisos 4e-3 (hz:1c2e2347:D7): desde cuándo está la cancelación en curso; «Liberar» la regresa como `cancelacionDesde`. */
    val desde: String? = null)
@Serializable data class SobreDeLaCuenta(
    val id: String, val ultimos4: String, val monto: Double, val saldo: Double, val status: String, val venceEl: String? = null,
    val deliveryChannel: String, val deliveryStatus: String? = null, val deliveredAt: String? = null,
    val deliveryErrorCode: String? = null, val deliveryError: String? = null, val destino: String? = null, val recipientName: String? = null,
    val usada: Boolean, val puedeReenviar: Boolean, val puedeCambiarDestino: Boolean, val puedeRevelar: Boolean,
    val cambiarDestinoPideGerente: Boolean = true, val revelarPideGerente: Boolean = true,
)
@Serializable data class CuentaDeTarjetas(val orderId: String, val orderNumber: String, val total: Double, val paymentStatus: String, val orderStatus: String, val purchaserName: String? = null, val sobres: List<SobreDeLaCuenta>, val cancel: Cancelacion)
@Serializable data class CodigoRevelado(
    val giftCardId: String? = null, val codigo: String, val pageToken: String, val pageUrl: String? = null,
    val ultimos4: String, val monto: Double, val saldo: Double, val venceEl: String? = null,
    val termsVersion: String? = null, val recipientName: String? = null, val purchaserName: String? = null, val message: String? = null,
) { override fun toString() = "CodigoRevelado(****)" }
@Serializable data class VerificacionPorTelefono(val proofToken: String, val expiresAt: String, val usableBalance: Double, val cards: List<TarjetaConsultada>, val hayMas: Boolean = false) {
    override fun toString() = "VerificacionPorTelefono(****)"
}
@Serializable data class ResultadoDeReenvio(val giftCardId: String, val deliveryStatus: String, val repuesta: Boolean, val ultimos4: String)
data class FalloDeTarjeta(
    val http: Int, val code: String?, val message: String?, val retryAfterSeg: Int?, val saldoDisponible: Double?,
    /** `STAMP_REWARD_AMOUNT_CHANGED` (tarjeta de sellos fase 1): lo que el premio descuenta AHORA, en PESOS (`details.discount`). */
    val premioAhora: Double? = null,
) {
    /** hz:4c6cc82a:D14: ya no tiene acceso a la sucursal. Llega como los de permiso (403 sin código) y sólo cambia lo que se LEE. */
    val sinAcceso get() = message == ServerErrorText.SIN_ACCESO_A_LA_SUCURSAL
}
sealed interface Respuesta<out T> {
    data class Ok<T>(val valor: T) : Respuesta<T>
    data class Rechazo(val fallo: FalloDeTarjeta) : Respuesta<Nothing>
    data object SinRespuesta : Respuesta<Nothing>
}
