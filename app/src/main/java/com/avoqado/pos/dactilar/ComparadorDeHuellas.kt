package com.avoqado.pos.dactilar

/** Saca la plantilla de una toma y compara plantillas: más parecido, más puntaje (umbrales en [ParametrosDactilares]). */
interface ComparadorDeHuellas {
    fun plantilla(img: ImagenDeHuella): ByteArray

    /**
     * Prepara [sonda] UNA vez y devuelve con qué compararla contra cada plantilla. Un dedo contra la lista entera prepara la sonda una
     * sola vez, no una por par (revisión final I2: con SourceAFIS eran 1–6 s por dedo con 500 personas).
     */
    fun contra(sonda: ByteArray): (ByteArray) -> Double
}
