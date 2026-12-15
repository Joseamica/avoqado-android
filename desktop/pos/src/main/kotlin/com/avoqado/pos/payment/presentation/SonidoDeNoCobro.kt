package com.avoqado.pos.payment.presentation

import android.content.Context
import com.avoqado.pos.settings.domain.PreferenciasDelAparato
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reemplazo de WINDOWS: misma firma que el de ANDROID, sin `ToneGenerator`. Toca el sonido de error de Windows («Windows Critical
 * Stop.wav»), no el de notificación: ése es el de los pedidos en línea y la cajera creería que llegó un pedido (Codex código r2 #1).
 * Tampoco el bip a secas: es el respaldo de los pedidos si falta su archivo (r3 #2). Sin el archivo, el bip; en otro hilo.
 */
@Singleton
class SonidoDeNoCobro @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencias: PreferenciasDelAparato,
) {
    private val sonido by lazy { android.media.Ringtone.deWindows("Windows Critical Stop.wav") }

    fun sonar() {
        if (!preferencias.ajustes.value.sonarSiNoSeCobra) return
        runCatching { sonido.play() }
    }
}
