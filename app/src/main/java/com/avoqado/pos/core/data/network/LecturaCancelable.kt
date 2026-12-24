package com.avoqado.pos.core.data.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * D22: una petición que se corta DE VERDAD (`call.cancel()`) si se cancela la corrutina. Con `execute()` dentro de
 * `withContext(IO)`, cancelar la corrutina dejaba la petición viva hasta su respuesta. Los errores salen igual que con
 * `execute()` (un IOException, o lo que lance un interceptor), y el cuerpo se lee completo antes de volver.
 *
 * D6 · Codex A3 #7: el hilo que la manda queda SUELTO y no se espera al cancelar. Renovar la sesión corre con otro cliente
 * dentro de la misma llamada y `call.cancel()` no la corta: esperar al hilo dejaba a quien la llamó sin tope.
 *
 * @return el código HTTP y el cuerpo (vacío si no hubo).
 */
suspend fun OkHttpClient.leerCancelable(request: Request): Pair<Int, String> {
    val call = newCall(request)
    // El hilo DEVUELVE su error en vez de lanzarlo: si se cancela, el IOException de `call.cancel()` no sustituye a la
    // cancelación (si no, la pantalla anotaba «sin red» por salir de ella).
    val respuesta = CompletableDeferred<Result<Pair<Int, String>>>()
    CoroutineScope(Dispatchers.IO).launch {
        respuesta.complete(runCatching { call.execute().use { response -> response.code to (response.body?.string() ?: "") } })
    }
    val r = try {
        respuesta.await()
    } catch (cancelada: CancellationException) {
        call.cancel()
        throw cancelada
    }
    return r.getOrThrow()
}

/**
 * hz:2ff61ccf:D6: corta la llamada porque la app ya no la quiere; [causa] es la de `invokeOnCancellation`. Con plazo total (`callTimeout`),
 * [ConnectivityInterceptor] no distingue una cancelada de una vencida y daba por caído al SERVIDOR: antes de cancelarla se le quita el plazo.
 * Un plazo vencido sí cuenta como falla: el de la corrutina (`withTimeout`) o el de la propia llamada.
 */
internal fun Call.cancelarPorAbandono(causa: Throwable?) {
    if (causa !is TimeoutCancellationException && !isCanceled()) timeout().clearTimeout()
    cancel()
}
