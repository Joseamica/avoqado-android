package com.avoqado.pos.dactilar

/** Saca la plantilla de una toma y compara dos plantillas: más parecido, más puntaje (umbrales en [ParametrosDactilares]). */
interface ComparadorDeHuellas {
    fun plantilla(img: ImagenDeHuella): ByteArray

    fun puntaje(a: ByteArray, b: ByteArray): Double
}
