package com.avoqado.pos.core.data.network

import com.avoqado.pos.core.util.ConnectivityMonitor
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * hz:83064746:D4: la petición es de una cola con reloj propio, que la reintenta sola. Su 500 exacto no apaga la bandera si la salud del
 * SERVIDOR contesta bien: es de ESA petición. Antes, una entrega que siempre daba 500 la apagaba en cada vuelta y toda la caja quedaba «Sin
 * conexión», con el efectivo sin subir. Con el SERVIDOR enfermo (su base caída), un 502/503/504 (el proxy) o sin respuesta, sí cuenta.
 */
object ColaConReloj

/** hz:9934d7f6:D2: la app pregunta sola cada pocos segundos; ni su falla ni su éxito dicen si hay conexión: lo deciden las de siempre. */
object SinOpinar

class ConnectivityInterceptor(
    private val connectivityMonitor: ConnectivityMonitor,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        if (chain.request().tag(SinOpinar::class.java) != null) return chain.proceed(chain.request())
        val response = try {
            chain.proceed(chain.request())
        } catch (e: IOException) {
            if (e is com.avoqado.pos.core.data.sync.AdmisionDePrecioQ16.Changed) throw e
            // Cerrar una pantalla cancela su petición, y eso no dice nada del servidor. Con `callTimeout` (el cobro),
            // OkHttp también cancela al vencer el plazo y aquí no se distingue: ésa sigue contando como falla, y quien cancela
            // una así le quita antes el plazo ([cancelarPorAbandono]). Una sesión que no se pudo renovar tampoco se ignora:
            // su falla viene de OTRA llamada, que el servidor sí contestó mal.
            val laCanceloLaApp = e !is SesionSinRenovar && chain.call().isCanceled() && chain.call().timeout().timeoutNanos() == 0L
            // hz:2ff61ccf:D4: la sesión sin renovar nace de un 401: el SERVIDOR sí contestó ESTA petición. Cuenta como un 5xx.
            val seAplaza = e is SesionSinRenovar && connectivityMonitor.aplazarLaCaida()
            if (!laCanceloLaApp && !seAplaza) connectivityMonitor.reportServerError()
            throw e
        }

        // D12 · RendirseRapido: alguien contestó, con el código que sea (un 5xx también).
        connectivityMonitor.anotarRespuesta()
        if (isServerDown(response)) {
            if (!connectivityMonitor.aplazarLaCaida()) connectivityMonitor.reportServerError()
        } else if (response.isSuccessful) {
            connectivityMonitor.reportServerSuccess()
        }

        return response
    }

    private fun isServerDown(response: Response): Boolean {
        // ngrok tunnel offline / edge errors
        if (response.header("ngrok-error-code") != null) return true

        // Aquí ya es un hilo de red: esperar a la salud sólo detiene a la cola que recibió el 500.
        if (response.code == 500 && response.request.tag(ColaConReloj::class.java) != null) return !kotlinx.coroutines.runBlocking {
            connectivityMonitor.elServidorContestaEn(ConnectivityMonitor.PLAZO_DE_LA_SALUD_DE_FONDO_MS, prenderLaBandera = false)
        }

        // 5xx — upstream proxy / server failure
        if (response.code in 500..599) return true

        // HTML error pages from proxies/CDNs when backend is down — only treat as "down" when
        // the status code is also non-success. A working backend can return HTML 4xx pages
        // (e.g. Express's default 404 handler when a route is misconfigured); those are routing
        // bugs, not connectivity failures, and shouldn't flip the offline banner to "Sin
        // conexión". Mirrors the 200..499 = "server is answering" rule used by pingServer().
        val contentType = response.header("content-type")?.lowercase().orEmpty()
        return contentType.startsWith("text/html") && response.code !in 200..499
    }
}
