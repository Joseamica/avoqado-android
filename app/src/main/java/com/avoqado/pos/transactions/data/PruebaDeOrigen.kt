package com.avoqado.pos.transactions.data

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * La prueba de origen de una respuesta: la ÚNICA del Reembolso, del Cambio (Codex apps r2-r3) y de la caja ([soloDeAvoqado]).
 *
 * - Cada petición sale con un `X-Correlation-ID` nuevo. Sólo NUESTRO servidor lo devuelve: lo hace su `requestLogger`, en
 *   producción desde el 9-ago-2026 (3868f6501).
 * - Un proxy, un portal o un túnel no lo devuelven. Su rechazo no prueba que el servidor no escribió nada, así que lo
 *   pendiente se conserva.
 * - Un reintento interno de la misma petición (sesión renovada, PIN de gerente) reusa su id. El eco sigue saliendo de quien la vio.
 */
internal fun <T> OkHttpClient.conPruebaDeOrigen(request: Request, leer: (respuesta: Response, delServidor: Boolean) -> T): T {
    val id = java.util.UUID.randomUUID().toString()
    return newCall(request.newBuilder().header(CORRELACION, id).build()).execute()
        .use { leer(it, it.header(CORRELACION) == id) }
}

/** El mismo cliente, pero una respuesta que no trae de vuelta el id de su petición es un fallo de red, no una respuesta (hz:29f1cd57:D2). */
internal fun OkHttpClient.soloDeAvoqado(): OkHttpClient = newBuilder().apply {
    // Va primero: así un reintento de adentro (sesión renovada, PIN de gerente) conserva su id, y lo demás de la cadena ve la respuesta como siempre.
    interceptors().add(0, Interceptor { cadena ->
        val id = java.util.UUID.randomUUID().toString()
        val respuesta = cadena.proceed(cadena.request().newBuilder().header(CORRELACION, id).build())
        if (respuesta.header(CORRELACION) != id) {
            respuesta.close()
            throw IOException("Contestó alguien que no es Avoqado (${respuesta.code})")
        }
        respuesta
    })
}.build()

internal const val CORRELACION = "X-Correlation-ID"
