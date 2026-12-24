package com.avoqado.pos.core.data.network

import okhttp3.Request

/**
 * hz:be9ff982:D1: esta caja sabe enseñar y entregar los pedidos ya pagados en línea que se preparan cuando la clienta llega. Las dos cabeceras van
 * SIEMPRE juntas (la segunda sola no cuenta) en `online-orders/to-pay` y en TODA lectura de `GET …/orders` y `GET …/orders/:orderId` (las de Retrofit,
 * en [ApiService]): sin ellas el SERVIDOR le esconde esas cuentas, que no salen en «Cuentas» y contestan 404. Un SERVIDOR viejo no las mira.
 */
internal fun Request.Builder.conPagadosAlLlegar(): Request.Builder =
    header("x-online-orders-al-llegar", "1").header("x-online-orders-pagados-al-llegar", "1")
