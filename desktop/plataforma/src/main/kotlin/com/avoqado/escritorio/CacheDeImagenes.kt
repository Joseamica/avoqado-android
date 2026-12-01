package com.avoqado.escritorio

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.net.URI
import java.util.Collections

/** Imágenes por URL con caché en memoria (las fotos de productos). */
object CacheDeImagenes {
    // ponytail: LRU de 200 en memoria, sin disco; agregar caché en disco si el catálogo sin red lo pide.
    private val memoria: MutableMap<String, ImageBitmap> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, ImageBitmap>) = size > 200
        },
    )

    fun enMemoria(url: String): ImageBitmap? = memoria[url]

    fun cargar(url: String): ImageBitmap? = memoria[url] ?: runCatching {
        val conexion = URI(url).toURL().openConnection().apply { connectTimeout = 5_000; readTimeout = 15_000 }
        val bytes = conexion.getInputStream().use { it.readBytes() }
        org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
    }.onFailure { android.util.Log.w("Imagen", "No se pudo cargar $url: ${it.message}") }
        .getOrNull()?.also { memoria[url] = it }

    /**
     * Como [cargar], pero con tope, para el logo del kiosco (Codex contacto r1 #5): no baja más de [maxBytes], rechaza lo que pasa de
     * [MAX_PIXELES] y decodifica reducido a [LADO_MAX] px por lado. Pasado el tope es null («sin logo») y NO se guarda. Si carga, queda
     * en la misma caché en memoria que lee `AsyncImage`. [cargar] no cambia para las demás pantallas.
     */
    fun cargarConTope(url: String, maxBytes: Int = MAX_BYTES_DEL_LOGO): ImageBitmap? = memoria[url] ?: runCatching {
        val conexion = URI(url).toURL().openConnection().apply { connectTimeout = 5_000; readTimeout = 15_000 }
        val bytes = conexion.getInputStream().use { it.readNBytes(maxBytes + 1) }
        if (bytes.size > maxBytes) return@runCatching null
        val imagen = org.jetbrains.skia.Image.makeFromEncoded(bytes)
        if (imagen.width.toLong() * imagen.height > MAX_PIXELES) return@runCatching null
        val lado = maxOf(imagen.width, imagen.height)
        val final = if (lado <= LADO_MAX) imagen else {
            val k = LADO_MAX.toDouble() / lado
            val ancho = (imagen.width * k).toInt().coerceAtLeast(1)
            val alto = (imagen.height * k).toInt().coerceAtLeast(1)
            val superficie = org.jetbrains.skia.Surface.makeRasterN32Premul(ancho, alto)
            superficie.canvas.drawImageRect(imagen, org.jetbrains.skia.Rect.makeWH(ancho.toFloat(), alto.toFloat()))
            superficie.makeImageSnapshot()
        }
        final.toComposeImageBitmap()
    }.onFailure { android.util.Log.w("Imagen", "No se pudo cargar $url: ${it.message}") }
        .getOrNull()?.also { memoria[url] = it }

    const val MAX_BYTES_DEL_LOGO = 5 * 1024 * 1024
    private const val MAX_PIXELES = 16_000_000L
    private const val LADO_MAX = 1024
}
