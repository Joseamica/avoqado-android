package com.avoqado.pos.core.data.network

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.withLock

/**
 * UN solo refresco a la vez de la sesión de cada persona, en toda la app.
 *
 * Por persona y no uno para toda la caja (hz:45c542ef:D4, Codex código r4): con varias sesiones guardadas, cada una tiene su propia llave, y
 * que el SERVIDOR se tarde con la de Ana no detiene el cobro de Carla. Por persona y no por sello: el sello cambia cuando su sesión pasa de la
 * pantalla a guardada o al revés, y la llave es la misma.
 *
 * 🔴 Existe porque el refresco tiene DOS caminos y sólo uno tenía candado:
 * `TokenRefreshAuthenticator` (el 401 de cualquier petición) y `AuthRepository`
 * (`repairCurrentVenueBinding` / `refreshTokensForBiometric`, por Retrofit). El candado
 * privado del autenticador no podía verlos a los dos.
 *
 * Medido en la Sunmi D3 el 2026-09-02 16:07: el POS despertó del background, seis
 * peticiones vencidas salieron juntas y el servidor recibió DOS refrescos solapados 915 ms.
 * El servidor rota el refresh token en cada refresco, así que el segundo llegó con un grant
 * ya consumido, recibió «Tu sesión ya no es válida» y la app cerró sesión sola — el aparato
 * se quedó en la pantalla de bienvenida y nadie pudo cobrar hasta que alguien volvió a
 * entrar. Con red intermitente (el mostrador del ICP) es MÁS probable, porque reintentar
 * varias peticiones a la vez es justo lo que dispara el doble refresco.
 *
 * 🔑 Serializa, NO comparte resultado entre caminos distintos: quien entra segundo relee el
 * refresh token ya rotado y hace el suyo con datos frescos. Compartir el resultado sería
 * incorrecto para `repairCurrentVenueBinding`, cuyo refresco lleva un propósito propio
 * (re-ligar el token al venue actual) que el del autenticador no cumple. Dentro del
 * autenticador, el reuso del resultado entre hilos sigue viviendo donde ya estaba.
 *
 * `ReentrantLock` y no `Mutex` de coroutines: lo toman los dos mundos — el autenticador
 * desde un hilo bloqueante de OkHttp y el repositorio desde una corrutina. Un candado que
 * sólo uno de los dos puede tomar no es un candado.
 */
@Singleton
class RefrescoExclusivo @Inject constructor() {

    private val turnos = ConcurrentHashMap<String, ReentrantLock>()

    private fun turnoDe(quien: String?) = turnos.getOrPut(quien.orEmpty()) { ReentrantLock(true) }

    /** [quien]: el `staffId` de quien es la llave. */
    fun <T> enExclusiva(quien: String?, bloque: () -> T): T = turnoDe(quien).withLock { bloque() }

    /** Lo mismo, sin formarse: `null` si alguien está renovando la de [quien] en este momento. */
    fun <T : Any> siEstaLibre(quien: String?, bloque: () -> T): T? {
        val turno = turnoDe(quien)
        if (!turno.tryLock()) return null
        return try { bloque() } finally { turno.unlock() }
    }
}
