package com.avoqado.pos.timeclock.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.dactilar.HuellaDelPin
import com.avoqado.pos.dactilar.QuienEntro
import com.avoqado.pos.dactilar.huellaDelPin
import com.avoqado.pos.timeclock.data.ErrorDelServidor
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.timeclock.data.model.StaffData
import kotlinx.coroutines.CoroutineScope

/**
 * Lo que el reloj checador recuerda entre pasos: quién se identificó y con qué PIN, y si fue con el dedo (hz:45c542ef:D1), con qué
 * huella. La Entrada, la foto, la Salida y los descansos mandan ese mismo PIN con esa huella.
 *
 * - «Primera vez»: lo tecleado viaja sin huella (entra quien diga el PIN, como hoy) y, si es la persona del dedo, su PIN queda en la
 *   cajita.
 * - `HUELLA_PIN_VIEJO` en CUALQUIER paso (también en la foto): la hoja vuelve al teclado con el texto del SERVIDOR y olvida el PIN y
 *   la huella, así nada se reintenta con el PIN anterior. Cualquier otro error (401, 403, 429, sin red…) se dice y no toca la cajita.
 *
 * [alcance] debe vivir más que la hoja: ahí corre el olvido del PIN viejo.
 */
internal class EstadoDelChecador(
    private val repository: TimeEntryRepository,
    private val venueId: String?,
    private val dedoAPin: DedoAPin?,
    private val alcance: CoroutineScope,
) {
    var pantalla by mutableStateOf(TimeClockScreen.PIN_ENTRY)
    /** Lo tecleado. El PIN de la cajita nunca pasa por aquí: no se pinta. */
    var pin by mutableStateOf("")
    var staffData by mutableStateOf<StaffData?>(null)
    var error by mutableStateOf<String?>(null)

    /** La «Primera vez» de quien puso el dedo: viaja con lo que se teclee (se queda hasta otro dedo). */
    var primeraVez by mutableStateOf<DelDedo.PrimeraVez?>(null)
        private set

    /** Con qué se identificó: lo usan las acciones siguientes. */
    private var pinDeLasAcciones = ""
    private var dedoDeLasAcciones: DelDedo? = null

    fun recordar(dedo: DelDedo.PrimeraVez) {
        primeraVez = dedo
        error = null
    }

    suspend fun identificar(confirmado: String, dedo: DelDedo?) {
        error = null
        val r = repository.identifyStaff(confirmado, dedo.huellaDelPin())
        r.onSuccess {
            staffData = it
            pinDeLasAcciones = confirmado
            dedoDeLasAcciones = dedo
            pantalla = TimeClockScreen.IDENTIFIED
        }.onFailure {
            error = it.message ?: "PIN incorrecto"
            pin = ""
        }
        alContestar(dedo, confirmado, r.getOrNull()?.let { QuienEntro.Staff(it.id) }, r)
    }

    /** Una acción de quien se identificó, con su PIN y su huella. Si falla, [error] ya dice por qué. */
    suspend fun <T> conSuPin(accion: suspend (pin: String, huella: HuellaDelPin?) -> Result<T>): Result<T> {
        error = null
        val pinUsado = pinDeLasAcciones
        val dedo = dedoDeLasAcciones
        val r = accion(pinUsado, dedo.huellaDelPin()).onFailure { error = it.message }
        alContestar(dedo, pinUsado, null, r)
        return r
    }

    fun empezarDeNuevo() {
        olvidarA()
        error = null
        primeraVez = null
    }

    /** Primero el texto (ya está en [error]); después lo que el dedo hace con la respuesta. */
    private suspend fun alContestar(dedo: DelDedo?, pinUsado: String, entro: QuienEntro?, r: Result<*>) {
        val code = (r.exceptionOrNull() as? ErrorDelServidor)?.code
        if (code == DedoAPin.HUELLA_PIN_VIEJO) olvidarA()
        if (venueId != null) dedoAPin?.alContestar(venueId, dedo, pinUsado, entro, code, alcance)
    }

    /** De vuelta al teclado, sin nadie identificado: ni su PIN ni su huella se quedan. */
    private fun olvidarA() {
        pin = ""
        pinDeLasAcciones = ""
        dedoDeLasAcciones = null
        staffData = null
        pantalla = TimeClockScreen.PIN_ENTRY
    }
}
