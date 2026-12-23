package com.avoqado.pos.giftcards.domain

import com.avoqado.pos.core.util.formatMoney

/**
 * Permisos 4e-3 (hz:1c2e2347:D7): las llaves del PIN de gerente de vender, cancelar y liberar tarjetas de regalo, letra por letra
 * como las espera el SERVIDOR, y lo que lee el gerente en el teclado.
 */
object LlavesDeTarjetas {
    fun vender(idempotencyKey: String, totalCentavos: Long): String = "tarjetas:vender:$idempotencyKey:$totalCentavos"

    fun cancelarVenta(orderId: String, operationKey: String): String = "tarjetas:cancelar-venta:$orderId:$operationKey"

    fun liberarCancelacion(orderId: String, operationKey: String): String = "tarjetas:liberar-cancelacion:$orderId:$operationKey"

    fun textoDeVender(totalCentavos: Long): String = "Vender tarjetas de regalo por ${formatMoney(totalCentavos / 100.0)}"

    fun textoDeCancelar(folio: String?): String = "Cancelar la venta de tarjetas de regalo${conFolio(folio)}"

    fun textoDeLiberar(folio: String?): String =
        "Liberar la venta${conFolio(folio)} · ${TextosDeTarjetas.COMPROBE_NO_DEVUELTO}. Las tarjetas volverán a estar disponibles"

    private fun conFolio(folio: String?) = if (folio.isNullOrBlank()) "" else " #$folio"
}
