package com.avoqado.pos.payment.presentation

import android.content.Context
import android.media.RingtoneManager
import com.avoqado.pos.settings.domain.PreferenciasDelAparato
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Reemplazo de WINDOWS: misma firma que el de ANDROID, sin `ToneGenerator`; toca el sonido de notificación del sistema. */
@Singleton
class SonidoDeNoCobro @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencias: PreferenciasDelAparato,
) {
    fun sonar() {
        if (!preferencias.ajustes.value.sonarSiNoSeCobra) return
        runCatching { RingtoneManager.getRingtone(context, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))?.play() }
    }
}
