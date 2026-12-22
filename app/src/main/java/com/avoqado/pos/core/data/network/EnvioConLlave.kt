package com.avoqado.pos.core.data.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * hz:95925cb6:D3: un POST que el SERVIDOR reconoce por su `Idempotency-Key` (`conClave`): repetirlo con la misma llave contesta lo
 * que ya se hizo, sin hacerlo otra vez ni pedir otro PIN. Sólo para rutas que leen esa llave.
 *
 * Si la respuesta se pierde, la pregunta la contesta el SERVIDOR, nunca la tablet comparando datos (podría tomar a otra persona, o
 * la venta de otra caja). Se repite sola una vez, salvo que ya se haya esperado el plazo completo, y esa repetición nunca abre el
 * teclado del gerente: nadie la tocó, y su formulario pudo cerrarse. Si sigue en duda, [Desenlace.SinConfirmar] y la llave se queda
 * para el siguiente «Guardar» con lo mismo. Sólo en memoria: si la app muere, el formulario también. Lo que deba aguantar eso se
 * guarda con `antesDeMandar` y se regresa con [recordar] (hz:16b4e757:D3).
 */
class EnvioConLlave(
    private val client: OkHttpClient,
    /** Cuánto vale una llave en duda. */
    private val vigenciaNanos: Long = VIGENCIA_NANOS,
) {
    sealed interface Desenlace {
        /** El SERVIDOR contestó, y eso es lo que pasó. */
        data class Respondio(val codigo: Int, val cuerpo: String) : Desenlace

        /** Se mandó y no sabemos si quedó. Nunca es «falló». */
        data object SinConfirmar : Desenlace

        /** Seguro no salió del aparato. */
        data object NuncaSalio : Desenlace
    }

    private class Intento(val llave: String, val desdeNanos: Long)

    /** Lo mandado que todavía no tiene una respuesta cierta: dirección y cuerpo → su llave. */
    private val abiertos = ConcurrentHashMap<String, Intento>()

    /** Reloj monotónico (las pruebas lo adelantan). */
    internal var reloj: () -> Long = System::nanoTime

    /** Tope de la repetición sola: quien espera ya esperó una vez, no le cuesta otro plazo entero. */
    internal var plazoDeLaRepeticionMs = 10_000L

    private fun vencio(intento: Intento) = reloj() - intento.desdeNanos >= vigenciaNanos

    /** El cuerpo que se mandó a [url] y sigue sin una respuesta cierta, o null. Mandar ESE lo termina; otro cuerpo es otro envío. */
    fun enDuda(url: String): String? =
        abiertos.entries.firstOrNull { it.key.startsWith("$url\n") && !vencio(it.value) }?.key?.substringAfter('\n')

    /** Un envío que quedó en duda antes de que se cerrara la app, hace [edadMs]. */
    fun recordar(url: String, json: String, llave: String, edadMs: Long) {
        abiertos.putIfAbsent("$url\n$json", Intento(llave, reloj() - TimeUnit.MILLISECONDS.toNanos(edadMs)))
    }

    /**
     * @param confirma ¿este cuerpo de un 2xx es el de NUESTRA ruta? Uno cortado o ajeno (la página de un WiFi con portal) no es un «sí».
     * @param antesDeMandar recibe la llave de un envío nuevo antes de tocar la red, para guardarla en disco.
     * @param cabeceras las de la petición (sello, PIN del gerente…). Un [SesionCambiada] se relanza: entró otra persona.
     */
    suspend fun post(
        url: String,
        json: String,
        confirma: (String) -> Boolean,
        antesDeMandar: suspend (String) -> Unit = {},
        cabeceras: Request.Builder.() -> Unit = {},
    ): Desenlace {
        val firma = "$url\n$json"
        val nuevo = Intento(UUID.randomUUID().toString(), reloj())
        // ponytail: una llave en duda vale 10 min; después, el único del SERVIDOR (teléfono, versión de la tarjeta) dice la verdad.
        abiertos.entries.removeAll { vencio(it.value) }
        val intento = abiertos.putIfAbsent(firma, nuevo) ?: nuevo
        if (intento === nuevo) antesDeMandar(nuevo.llave)
        val peticion = Request.Builder().url(url).apply(cabeceras)
            .header("Idempotency-Key", intento.llave)
            .post(json.toRequestBody("application/json".toMediaType()))
            .build()
        var pudoLlegar = intento !== nuevo
        var repetir = true
        for (vuelta in 1..2) {
            val sola = vuelta == 2
            if (sola && (!pudoLlegar || !repetir)) break
            if (sola) delay(ESPERA_MS)
            val envio = if (sola) peticion.newBuilder().header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1").build() else peticion
            try {
                val (codigo, cuerpo) = withContext(Dispatchers.IO) {
                    val llamada = client.newCall(envio)
                    if (sola) llamada.timeout().timeout(plazoDeLaRepeticionMs, TimeUnit.MILLISECONDS)
                    llamada.execute().use { it.code to (it.body?.string() ?: "") }
                }
                val duda = when {
                    codigo == 408 || codigo >= 500 -> true
                    codigo in 200..299 -> !confirma(cuerpo)
                    // La primera con esta llave sigue en el SERVIDOR.
                    codigo == 409 -> "IDEMPOTENCY_IN_FLIGHT" in cuerpo
                    // Se contestan antes de mirar la llave: no dicen nada del envío anterior.
                    codigo == 401 || codigo == 429 -> pudoLlegar
                    // El de un intermediario tampoco. Y el nuestro a la repetición sola: el siguiente «Guardar» sí pide el PIN.
                    codigo == 403 -> pudoLlegar && (sola || !RespuestaProhibida.esDenegacionPropia(cuerpo))
                    else -> false
                }
                if (!duda) {
                    // Nuestro 403 también se contesta antes de mirar la llave: dice que falta permiso, no qué pasó con lo que quedó
                    // en duda. Cancelar el PIN del gerente no la suelta (hz:16b4e757:D3).
                    if (codigo != 403 || !pudoLlegar) abiertos.remove(firma, intento)
                    return Desenlace.Respondio(codigo, cuerpo)
                }
                pudoLlegar = true
            } catch (e: SesionCambiada) {
                throw e
            } catch (e: IOException) {
                if (e !is SesionSinRenovar && !nuncaSalio(e)) pudoLlegar = true
                // Con el SERVIDOR colgado ya se esperó el plazo completo: no se espera otro igual.
                repetir = e !is InterruptedIOException
            }
        }
        if (pudoLlegar) return Desenlace.SinConfirmar
        abiertos.remove(firma, intento)
        return Desenlace.NuncaSalio
    }

    companion object {
        private const val ESPERA_MS = 1_000L
        private const val VIGENCIA_NANOS = 10 * 60_000_000_000L
    }
}

/**
 * Seguro no salió del aparato: no conectó. Si OkHttp ya había intentado antes con otra conexión (`suppressed`), ese intento pudo
 * llegar: entonces es dudosa. La marca del reenvío con el PIN (hz:a3cf9914:D28) no es otro intento.
 */
internal fun nuncaSalio(e: Throwable): Boolean = e.suppressed.none { it !== EnviadoConAutorizacion } && (
    e is ConnectException || e is UnknownHostException || e is NoRouteToHostException ||
        e is SSLHandshakeException || e is SSLPeerUnverifiedException
    )
