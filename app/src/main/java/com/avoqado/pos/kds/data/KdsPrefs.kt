package com.avoqado.pos.kds.data

import android.content.Context
import com.avoqado.pos.kds.domain.KDSOrder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lo que ESTA tablet recuerda de su pantalla de cocina (spec 2026-09-27 §4 «Tablet» y §7): qué estación atiende —por
 * NEGOCIO, porque la misma tablet puede entrar a dos sucursales— y el sonido y la letra grande. Ajuste del APARATO
 * (patrón `CustomerDisplayPrefs`), no del negocio: el servidor no se entera. Espejo de `KDSPrefs` de iOS.
 */
@Singleton
class KdsPrefs @Inject constructor(@ApplicationContext context: Context) {

    private val prefs = context.getSharedPreferences("avoqado_kds", Context.MODE_PRIVATE)

    fun estacion(venueId: String): String? = prefs.getString("station_$venueId", null)

    fun guardarEstacion(venueId: String, stationId: String) {
        prefs.edit().putString("station_$venueId", stationId).apply()
    }

    /** Las pruebas lo cambian para escribir sin otro hilo (patrón `PendingGrantQueue.io`). */
    internal var io: CoroutineDispatcher = Dispatchers.IO

    /** Una foto a la vez y en el orden en que se pidieron: una foto vieja no pisa a una nueva. */
    private val escribiendoFoto = Mutex()

    /**
     * Codex 3.6 (#2): la última lista buena del servidor para ESTA sucursal y estación. Al abrir sin internet (tablet
     * reiniciada), el tablero arranca con ella: lo que el servidor ya devolvía y la copia local ya retiró no desaparece de la
     * cocina. Una lectura buena la reescribe. Espejo de `KDSPrefs.guardarFoto` de iOS.
     *
     * hz:128dcac1:D1 #3: `commit()` en un hilo de disco, no `apply()`: al regresar, la foto ya está en el disco y quien llama
     * puede anunciar o retirar las copias del WiFi. `false` = el disco no la aceptó; Android ya cambió su memoria, así que se
     * regresa a lo que tiene el disco (memoria `sharedpreferences-commit-false-memoria-ya-cambio`, como `PendingGrantQueue`).
     * No se detiene la app: al reabrir leería del disco esa misma foto anterior. Una vez pedida no se cancela (cerrar la pantalla
     * mientras espera su turno no la tira; Codex r1 #1).
     */
    suspend fun guardarFoto(venueId: String, stationId: String, comandas: List<KDSOrder>, tomadaEnMillis: Long = System.currentTimeMillis()): Boolean =
        withContext(NonCancellable) {
            escribiendoFoto.withLock {
                withContext(io) {
                    val llave = llaveDeFoto(venueId, stationId)
                    val anterior = prefs.getString(llave, null)
                    val texto = json.encodeToString(FotoDelTablero.serializer(), FotoDelTablero(tomadaEnMillis, comandas))
                    prefs.edit().putString(llave, texto).commit().also { ok ->
                        if (!ok) prefs.edit().putString(llave, anterior).commit()
                    }
                }
            }
        }

    /** La foto de esa sucursal y estación si tiene menos de 12 h (el horizonte del LISTO local); `null` si no hay, venció o es ilegible. */
    fun foto(venueId: String, stationId: String, ahora: Long = System.currentTimeMillis()): List<KDSOrder>? {
        val texto = prefs.getString(llaveDeFoto(venueId, stationId), null) ?: return null
        val foto = runCatching { json.decodeFromString(FotoDelTablero.serializer(), texto) }.getOrNull() ?: return null
        return foto.comandas.takeIf { ahora - foto.tomadaEnMillis in 0 until KdsTicketsLocalesStore.VIGENCIA_MS }
    }

    @Serializable
    private data class FotoDelTablero(val tomadaEnMillis: Long, val comandas: List<KDSOrder>)

    private fun llaveDeFoto(venueId: String, stationId: String) = "board_${venueId}_$stationId"

    private val json = Json { ignoreUnknownKeys = true }

    var sonido: Boolean
        get() = prefs.getBoolean(SONIDO, true)
        set(valor) = prefs.edit().putBoolean(SONIDO, valor).apply()

    var letraGrande: Boolean
        get() = prefs.getBoolean(LETRA_GRANDE, false)
        set(valor) = prefs.edit().putBoolean(LETRA_GRANDE, valor).apply()

    private companion object {
        const val SONIDO = "sound"
        const val LETRA_GRANDE = "large_font"
    }
}
