package com.avoqado.pos.dactilar

/** Provisionales hasta medirlos en el laboratorio con el lector real (hz:45c542ef:D1). Todos aquí y en ningún otro lado. */
object ParametrosDactilares {
    const val ANCHO = 384
    const val ALTO = 290
    const val DPI = 512
    const val UMBRAL_IDENTIFICAR = 60.0
    const val MARGEN_SOBRE_EL_SEGUNDO = 10.0
    const val UMBRAL_ENTRE_TOMAS = 40.0
    const val TOMAS = 6
    const val TOQUES_MAXIMOS = 12
    const val FALLOS_SEGUIDOS = 3
    const val PAUSA_TRAS_FALLOS_MS = 30_000L
    const val REFRESCO_MS = 300_000L
    const val REFRESCO_AL_FALLAR_MS = 30_000L
    const val VERSION_DEL_PERMISO = "2026-12-03"
    const val FORMATO = "sourceafis-3.18.1-cbor"
}
