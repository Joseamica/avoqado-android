package com.avoqado.pos.dactilar

/** Provisionales hasta medirlos en el laboratorio con el lector real (hz:45c542ef:D1). Todos aquí y en ningún otro lado. */
object ParametrosDactilares {
    const val ANCHO = 384
    const val ALTO = 290
    const val DPI = 512
    /**
     * 40 y no 60 (sesión del dedo, 9-dic; el founder eligió A): con 60, 5 de 28 toques del dedo correcto salían «No reconocí»
     * (57, 56, 52, 51, 31); con 40, 1 de 28. Dedos de otra persona o quitados: máximo 21.3. SourceAFIS documenta 40 ≈ 0.01 % de
     * falsos parecidos; el margen sobre el segundo lugar sigue en 10.
     */
    const val UMBRAL_IDENTIFICAR = 40.0
    const val MARGEN_SOBRE_EL_SEGUNDO = 10.0
    const val UMBRAL_ENTRE_TOMAS = 40.0
    /** 4 y no 6 (sesión del dedo, 9-dic): con 6 el registro se vencía antes de juntarlas; la medición del 8-dic da 4.1 toques y reconoce 100 %. */
    const val TOMAS = 4
    const val TOQUES_MAXIMOS = 12
    const val FALLOS_SEGUIDOS = 3
    const val PAUSA_TRAS_FALLOS_MS = 30_000L
    const val REFRESCO_MS = 60_000L
    const val REFRESCO_AL_FALLAR_MS = 30_000L
    const val REINTENTOS_LISTA_VIEJA = 3

    /** La llave del alta vale 3 min en el SERVIDOR desde «empezar» (`llaveDeAlta.ts`); la caja la da por vencida 10 s antes. */
    const val PLAZO_DEL_ALTA_MS = 3 * 60_000L - 10_000L
    const val FORMATO = "sourceafis-3.18.1-cbor"
}
