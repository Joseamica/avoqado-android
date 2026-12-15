package com.avoqado.pos.payment.presentation

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import com.avoqado.pos.settings.domain.PreferenciasDelAparato
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * El tono de «no se cobró la tarjeta»: lo pide [TonoDeNoCobro] cuando el aviso rojo aparece en pantalla. Un tono propio de error, distinto al timbre de los pedidos en
 * línea. Apagado en Ajustes › Sonidos, no suena. 🔴 Nunca lanza: un sonido no puede tumbar un cobro.
 * WINDOWS tiene su reemplazo (`desktop/pos/…/SonidoDeNoCobro.kt`, el sonido del sistema): no hay `ToneGenerator`.
 */
@Singleton
class SonidoDeNoCobro @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencias: PreferenciasDelAparato,
) {
    fun sonar() {
        if (!preferencias.ajustes.value.sonarSiNoSeCobra) return
        runCatching {
            val tono = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tono.startTone(ToneGenerator.TONE_PROP_NACK, DURACION_MS)
            Handler(Looper.getMainLooper()).postDelayed({ runCatching { tono.release() } }, DURACION_MS + 100L)
        }
    }

    private companion object {
        const val DURACION_MS = 400
    }
}
