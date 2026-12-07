package com.avoqado.pos.dactilar

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Lo que el teclado hace con un dedo reconocido. */
sealed interface DelDedo {
    /** La caja tiene su PIN: lo manda por ella, con `paraStaffVenueId` y `huellaRevision` de [huella]. */
    data class MandarPin(val pin: String, val huella: HuellaDeLaSucursal) : DelDedo {
        override fun toString() = "MandarPin(huella=$huella)"   // el PIN no sale ni por accidente
    }

    /** Primera vez con su dedo en esta caja: teclea su PIN, y si el SERVIDOR dice que es suyo se guarda en la cajita. */
    data class PrimeraVez(val huella: HuellaDeLaSucursal) : DelDedo
}

/**
 * Decide qué PIN manda el dedo de una persona en esta caja (hz:45c542ef:D1): el de la cajita, si lo guardó para esta revisión de su
 * huella, o «Primera vez». Si el SERVIDOR rechaza un PIN que vino de la cajita con `HUELLA_PIN_VIEJO` (ya no es suyo, su huella se
 * quitó o es una revisión vieja), se borra ESE PIN y se pide la lista; cualquier otro rechazo (401, 403, 429, sin red…) no toca nada.
 */
class DedoAPin @Inject constructor(
    private val cajita: CajitaDePines,
    private val sincronizador: SincronizadorDeHuellas,
) {
    fun que(venueId: String, h: HuellaDeLaSucursal): DelDedo =
        cajita.pinDe(venueId, h.staffVenueId, h.revision)?.let { DelDedo.MandarPin(it, h) } ?: DelDedo.PrimeraVez(h)

    /** Sólo el PIN de la revisión [h] que se mandó: un rechazo tardío de la huella vieja no borra el de la nueva. */
    suspend fun rechazado(venueId: String, h: HuellaDeLaSucursal, code: String) {
        if (code != HUELLA_PIN_VIEJO) return
        withContext(Dispatchers.IO) {
            cajita.quitar(venueId, h.staffVenueId, h.revision)
            sincronizador.pedirAhora(venueId, forzar = true)
        }
    }

    companion object {
        const val HUELLA_PIN_VIEJO = "HUELLA_PIN_VIEJO"
    }
}
