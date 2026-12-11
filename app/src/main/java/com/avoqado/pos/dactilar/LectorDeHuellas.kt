package com.avoqado.pos.dactilar

import kotlinx.coroutines.flow.StateFlow

/** Si esta caja tiene lector de huellas y si se puede usar (hz:45c542ef:D1). En ANDROID siempre [SinLector] por ahora. */
sealed interface EstadoDelLector {
    data object SinLector : EstadoDelLector
    data object SinControlador : EstadoDelLector
    data object Listo : EstadoDelLector
}

/** Una toma: gris de 8 bits por píxel, renglón por renglón. */
class ImagenDeHuella(val pixeles: ByteArray, val ancho: Int, val alto: Int)

interface LectorDeHuellas {
    val estado: StateFlow<EstadoDelLector>

    /** Espera un dedo hasta [timeoutMs]. null si no lo pusieron, si no hay lector o si se desconectó: nunca lanza (salvo al cancelar). */
    suspend fun capturar(timeoutMs: Long): ImagenDeHuella?

    /** Las rutas de los lectores conectados, para «Elige el lector» cuando hay más de uno. Sin lector (o en ANDROID), ninguna; nunca lanza. */
    fun lectores(): List<String> = emptyList()
}
