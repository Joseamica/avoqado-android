package com.avoqado.pos.tables.domain

/**
 * Permisos 4e-5 (hz:1c2e2347:D7): las llaves del PIN de gerente en Mesas, letra por letra como las espera el SERVIDOR (molde
 * `LlavesDeCuenta`). La versión y los centavos van enteros, sin relleno.
 */
object LlavesDeMesa {
    /** [localOrderId] es el UUID que esta tablet le dio a la cuenta: va en minúsculas. */
    fun abrirCuenta(localOrderId: String): String = "mesa:abrir:${localOrderId.lowercase()}"

    fun cobrarAjena(orderId: String): String = "cuenta:cobrar-ajena:$orderId"

    fun cortesia(orderId: String, version: Int, centavos: Int): String = "cuenta:cortesia:$orderId:$version:$centavos"

    fun cargo(orderId: String, serviceChargeId: String, centavos: Int): String = "cuenta:cargo:$orderId:$serviceChargeId:$centavos"
}
