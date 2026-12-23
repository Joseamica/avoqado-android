package com.avoqado.pos.dactilar

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Lo que el teclado hace con un dedo reconocido. */
sealed interface DelDedo {
    /** La caja tiene su PIN: lo manda por ella, con `paraStaffVenueId` y `huellaRevision` de [huella]. */
    data class MandarPin(val pin: String, val huella: HuellaDeLaSucursal) : DelDedo {
        override fun toString() = "MandarPin(huella=$huella)"   // el PIN no sale ni por accidente
    }

    /**
     * Primera vez con su dedo en esta caja: teclea su PIN, y si el SERVIDOR dice que es suyo se guarda en la cajita. [epoca] es la del
     * aparato cuando puso el dedo (nunca la generación de la sesión: `saveLogin` la sube en cada relevo y tiraría el PIN).
     * [pinCambio]: no es la primera vez, el SERVIDOR rechazó el PIN que la caja tenía (`HUELLA_PIN_VIEJO`): el teclado dice «Tu PIN cambió».
     */
    data class PrimeraVez(val huella: HuellaDeLaSucursal, val epoca: Long, val pinCambio: Boolean = false) : DelDedo
}

/** La huella que viaja con el PIN: sólo la de un PIN de la cajita. Con «Primera vez» lo tecleado va sin ella (entra quien diga el PIN). */
fun DelDedo?.huellaDelPin(): HuellaDelPin? = (this as? DelDedo.MandarPin)?.huella?.paraElPin()

/**
 * Decide qué PIN manda el dedo de una persona en esta caja (hz:45c542ef:D1): el de la cajita, si lo guardó para esta revisión de su
 * huella, o «Primera vez». Si el SERVIDOR rechaza un PIN que vino de la cajita con `HUELLA_PIN_VIEJO` (ya no es suyo, su huella se
 * quitó o es una revisión vieja), se borra ESE PIN y se pide la lista; cualquier otro rechazo (401, 403, 429, sin red…) no toca nada.
 */
class DedoAPin @Inject constructor(
    private val cajita: CajitaDePines,
    private val sincronizador: SincronizadorDeHuellas,
    private val huellas: HuellasDeLaSucursal,
) {
    fun que(venueId: String, h: HuellaDeLaSucursal): DelDedo =
        cajita.pinDe(venueId, h.staffVenueId, h.revision)?.let { DelDedo.MandarPin(it, h) }
            ?: DelDedo.PrimeraVez(h, cajita.epoca(), pinCambio = cajita.pinCambio(venueId, h.staffVenueId, h.revision))

    /**
     * Lo que se hace con la respuesta del SERVIDOR a un PIN que trajo dedo, igual en «Cambiar usuario» y en la autorización:
     * - «Primera vez» y entró alguien: se guarda [pin] si [entro] es la persona del dedo, con la época de cuando lo puso, y si la lista
     *   todavía trae esa huella con esa revisión. Se guarda aunque la hoja ya se esté cerrando (al autorizar o al entrar, se va sola).
     * - Un PIN de la cajita con `HUELLA_PIN_VIEJO`: [rechazado] corre en [alcance], así el aviso no espera la lista de la sucursal. Corre
     *   en IO de principio a fin: no vuelve al hilo de pantalla tras la lista, que pudo cerrarse mientras tanto (ola E).
     * Cualquier otra respuesta (401, 403, 429, sin red…) no toca la cajita.
     */
    suspend fun alContestar(venueId: String, dedo: DelDedo?, pin: String, entro: QuienEntro?, code: String?, alcance: CoroutineScope) {
        when (dedo) {
            is DelDedo.PrimeraVez -> if (entro != null) {
                withContext(Dispatchers.IO + NonCancellable) { huellas.guardarPinSiSigue(venueId, dedo.huella, pin, entro, dedo.epoca) }
            }
            is DelDedo.MandarPin -> if (code == HUELLA_PIN_VIEJO) alcance.launch(Dispatchers.IO) { rechazado(venueId, dedo.huella, code) }
            null -> Unit
        }
    }

    /** La cajita SIGUE teniendo el PIN de [dedo] para su persona y su revisión (una lista nueva pudo quitarlo mientras tanto). */
    fun sigueGuardado(venueId: String, dedo: DelDedo.MandarPin): Boolean =
        cajita.pinDe(venueId, dedo.huella.staffVenueId, dedo.huella.revision) == dedo.pin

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

        /** El `message` del SERVIDOR con [HUELLA_PIN_VIEJO]: lo mismo dice la caja cuando ella sola sabe que ese PIN ya no vale. */
        const val TEXTO_PIN_VIEJO = "No pude usar tu huella: escribe tu PIN"
    }
}
