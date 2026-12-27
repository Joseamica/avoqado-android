package com.avoqado.pos.core.data.network

import com.avoqado.pos.core.data.sync.FotosDeMesas
import com.avoqado.pos.core.data.sync.SyncOutbox
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

/**
 * D5 · B2b, punto de paso ① (piloto `MESAS_SIN_RED`): toda escritura del cliente HTTP principal que mencione en su URL o en su
 * cuerpo una mesa vigilada ([FotosDeMesas]) borra su foto del disco ANTES de salir; si el disco falla, la petición no sale. No
 * cambia ninguna petición ni respuesta y no registra el cuerpo. Sin fotos ni lecturas vigiladas, no lee nada. Con el piloto
 * apagado nunca frena: una foto que no se pudo borrar queda muerta en memoria (`FotosDeMesas`).
 *
 * Excepciones: la ronda (`POST …/orders/{id}/items`) borra al VOLVER, con 2xx o 4xx (un 4xx descarta la fila aunque un intento
 * anterior quizá se aplicó); sin respuesta, con 409 o 5xx la ronda sigue en la cola y la foto se conserva. Y lo que sólo
 * reproduce o consulta: `/sync/intents` (la cola ya decide en ②), `/sync/recovery` y `/print-jobs/sync`. Y liberar la mesa
 * (`POST …/tables/{id}/clear`, B3 C1): el SERVIDOR la rechaza si alguna cuenta de la mesa debe y, si no, sólo cambia el estado de la
 * MESA (`clearTableInTransaction`): nunca toca el saldo de una cuenta, así que no invalida la foto. Era la que, justo después de
 * cobrar sin red, borraba la foto y dejaba la mesa en «Saldo por confirmar» al reabrir. Y «Terminar comanda» de la cocina
 * (`POST …/kds/orders/{id}/finish`, hz:6ee38407:D2 R3-1): sólo cambia la preparación de la comanda, nunca el saldo de una cuenta, y su
 * cuerpo de un solo uso contaría como que menciona todas las mesas.
 *
 * Los detalles de la cuenta (`POST …/orders/{id}/details`) que sólo cambian su tipo de pedido (hz:0dc01bdd:D1) también borran al VOLVER: sin
 * respuesta el cambio sigue por subir y no mueve lo que se debe; ya contestado, bien o mal, la cuenta se vuelve a leer.
 */
class PuertaDeLaFoto(private val fotos: FotosDeMesas) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val ruta = request.url.encodedPath
        if (request.method == "GET" || request.method == "HEAD" || EXCEPCIONES.any { ruta.endsWith(it) } ||
            request.method == "POST" && (LIBERAR_MESA.matches(ruta) || TERMINAR_COMANDA.matches(ruta))) return chain.proceed(request)
        val ronda = request.method == "POST" && RONDA.matches(ruta)
        val soloTipo = request.method == "POST" && DETALLES.matches(ruta) && cuerpoDe(request)?.let { SyncOutbox.soloCambiaElTipo("UPDATE_DETAILS", it) } == true
        val escritura = fotos.empezarEscritura(diferida = ronda || soloTipo) { textoDe(request) }
        // B3: la ruta (nunca el cuerpo) de cada escritura que tocó una mesa vigilada.
        if (escritura.ids.isNotEmpty()) android.util.Log.d(TAG, "${if (ronda || soloTipo) "En vuelo sobre" else "Foto borrada por"} ${request.method} $ruta")
        val response = try { chain.proceed(request) } catch (e: Throwable) { fotos.terminarEscritura(escritura); throw e }
        // hz:4e87da3e:D9: un 401 es un rechazo de la SESIÓN antes de tocar la cuenta (la de quien salió en un «Cambiar usuario», o una
        // que ya se cerró): la ronda no se aplicó y la foto sigue siendo verdad. Igual que el 409, no la borra.
        val borrar = ronda && (response.code in 200..299 || (response.code in 400..499 && response.code != 409 && response.code != 401)) ||
            soloTipo && (response.code in 200..299 || response.code in 400..499 && response.code != 401 && response.code != 403) // sin sesión o sin permiso no dice nada de la cuenta
        // Lo que ya pasó no se convierte en falla de red: si el disco no deja borrar, la foto queda muerta y la respuesta sigue
        // tal cual (un 4xx es rechazo y la ronda no queda pendiente sumando).
        fotos.terminarEscritura(escritura, borrar)
        if (borrar && escritura.ids.isNotEmpty()) android.util.Log.d(TAG, "Foto borrada al volver (${response.code}) $ruta")
        return response
    }

    /** URL + cuerpo. Null = no se puede leer sin consumirlo o pasa de 1 MB: cuenta como que menciona todo. */
    private fun textoDe(request: Request): String? =
        if (request.body == null) request.url.toString() else cuerpoDe(request)?.let { request.url.toString() + "\n" + it }

    private fun cuerpoDe(request: Request): String? {
        val cuerpo = request.body ?: return null
        if (cuerpo.isOneShot() || cuerpo.isDuplex() || cuerpo.contentLength() !in 0..LIMITE) return null
        return Buffer().also(cuerpo::writeTo).readUtf8()
    }

    private companion object {
        const val TAG = "📸 PuertaDeLaFoto"
        val RONDA = Regex(".*/orders/[^/]+/items/?")
        val LIBERAR_MESA = Regex(".*/tables/[^/]+/clear/?")
        val DETALLES = Regex(".*/orders/[^/]+/details/?")
        val TERMINAR_COMANDA = Regex(".*/kds/orders/[^/]+/finish/?")
        val EXCEPCIONES = listOf("/sync/intents", "/sync/recovery", "/print-jobs/sync")
        const val LIMITE = 1L * 1024 * 1024
    }
}
