package com.avoqado.pos.core.data.network

import com.avoqado.pos.BuildConfig
import com.avoqado.pos.core.data.local.SecureStorage
import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject

class AuthInterceptor @Inject constructor(
    private val secureStorage: SecureStorage,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        val requestBuilder = originalRequest.newBuilder()
            .header("Content-Type", "application/json")

        // Add ngrok header for debug builds to avoid browser warning page
        if (BuildConfig.DEBUG) {
            requestBuilder.header("ngrok-skip-browser-warning", "true")
        }

        // La petición sale con el sello de la sesión que la mandó, leído junto con su access (D4): si mientras viaja entra
        // o sale alguien, su 401 o su 403 no renueva ni reenvía con la sesión de otra persona. Va en un tag: no viaja.
        // La que ya trae su sello (el toque de una persona que manda dinero, o algo guardado) sale con la sesión de ESE sello, esté en la
        // pantalla o guardada (hz:45c542ef:D4); si ya no está en la caja, no sale con la de otra (Codex apps r8 #1).
        val pedido = originalRequest.sello
        val (sello, token) = secureStorage.selloYAccess().let { pantalla ->
            if (pedido == null || pedido == pantalla.first) pantalla
            else pedido to (secureStorage.accessSiSigue(pedido) ?: throw SesionCambiada())
        }
        requestBuilder.tag(SelloDePeticion::class.java, SelloDePeticion(sello))

        // Skip auth for login/refresh endpoints
        val path = originalRequest.url.encodedPath
        if (!path.contains("/auth/login") && !path.contains("/auth/refresh")) {
            if (token != null) {
                requestBuilder.header("Authorization", "Bearer $token")
            }
        }

        return chain.proceed(requestBuilder.build())
    }
}

/** Con qué [SecureStorage.generacion] salió una petición (D4). */
data class SelloDePeticion(val generacion: Long)

/** Una petición con su [SelloDePeticion] no salió porque mientras tanto entró o salió alguien (no es un corte de red). */
class SesionCambiada : java.io.IOException("La sesión cambió: no sale con la de otra persona")

/** El sello de una petición, si pasó por [AuthInterceptor]. */
val okhttp3.Request.sello: Long? get() = tag(SelloDePeticion::class.java)?.generacion

/**
 * D80: la generación de sesión con que arrancó una pasada de las colas sin red. Viaja en el contexto de sus corrutinas, así que el
 * cajón y la fila de Mesas que corre esa pasada mandan con el MISMO sello que sus cobros, sin pasarlo de mano en mano.
 */
class PasadaConSello(val generacion: Long) : kotlin.coroutines.AbstractCoroutineContextElement(PasadaConSello) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<PasadaConSello>
}

/** El sello de la pasada en curso, o `null` si quien llama no corre dentro de una ([PasadaConSello]). */
suspend fun selloDeLaPasadaEnCurso(): Long? = kotlinx.coroutines.currentCoroutineContext()[PasadaConSello]?.generacion

/** Le pone a la petición el [SelloDePeticion] de [generacion]; `null` la deja como estaba. */
fun okhttp3.Request.Builder.conSello(generacion: Long?): okhttp3.Request.Builder =
    apply { generacion?.let { tag(SelloDePeticion::class.java, SelloDePeticion(it)) } }
