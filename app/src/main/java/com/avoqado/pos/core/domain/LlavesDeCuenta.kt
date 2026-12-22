package com.avoqado.pos.core.domain

import com.avoqado.pos.core.util.formatMoney

/**
 * Permisos 4e-2 (hz:1c2e2347:D7): las llaves del PIN de gerente de «Cancelar cuenta» y «Regresar el saldo y cancelar», letra por
 * letra como las espera el SERVIDOR. La llave y el texto que lee el gerente salen del MISMO número de centavos.
 */
object LlavesDeCuenta {
    fun cancelar(orderId: String): String = "cuenta:cancelar:$orderId"

    /** [hastaCentavos] va entero, sin relleno (hasta 10 dígitos): es un `Long`, no un `Int`. */
    fun regresarSaldo(orderId: String, hastaCentavos: Long): String = "cuenta:regresar-saldo-y-cancelar:$orderId:$hastaCentavos"

    fun textoDeRegreso(hastaCentavos: Long): String =
        "Regresar hasta ${formatMoney(hastaCentavos / 100.0)} a las tarjetas de regalo y cancelar la cuenta"
}
