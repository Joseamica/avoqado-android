package com.avoqado.pos.payment.presentation

import android.content.Context
import com.avoqado.pos.settings.domain.PreferenciasDelAparato
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reemplazo de WINDOWS: misma firma que el de ANDROID, sin `ToneGenerator`. Toca el bip del sistema, no el sonido de notificación:
 * ése es el de los pedidos en línea y la cajera creería que llegó un pedido (Codex código r2 #1).
 */
@Singleton
class SonidoDeNoCobro @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencias: PreferenciasDelAparato,
) {
    fun sonar() {
        if (!preferencias.ajustes.value.sonarSiNoSeCobra) return
        runCatching { java.awt.Toolkit.getDefaultToolkit().beep() }
    }
}
