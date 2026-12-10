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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest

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
        val r = ocupado { repository.identifyStaff(confirmado, dedo.huellaDelPin()) }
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
        val r = ocupado { accion(pinUsado, dedo.huellaDelPin()) }.onFailure { error = it.message }
        alContestar(dedo, pinUsado, null, r)
        return r
    }

    /**
     * La Entrada. Si el SERVIDOR contesta 400 sin `code` («Ya tienes entrada registrada»), casi siempre es que la respuesta del
     * intento anterior se perdió y la entrada SÍ quedó (sesión del dedo, paso 10a): se relee a la persona y, si ya está adentro, es
     * un éxito con la hora del SERVIDOR. Nunca se manda otra entrada.
     */
    suspend fun <T> checarEntrada(accion: suspend (pin: String, huella: HuellaDelPin?) -> Result<T>): Result<Checada<T>> =
        checar(accion) { antes, ahora -> ahora.clockInTime?.takeIf { ahora.clockedIn }?.let { Checada.YaEstaba(it) } }

    /**
     * La Salida, con la misma relectura ante «No tienes entrada registrada». Sólo es éxito si el último turno cerrado es el MISMO que
     * la hoja enseñaba (misma hora de entrada) y no lo cerró la regla de «salida olvidada».
     */
    suspend fun <T> checarSalida(accion: suspend (pin: String, huella: HuellaDelPin?) -> Result<T>): Result<Checada<T>> =
        checar(accion) { antes, ahora ->
            val turno = ahora.lastEntry?.takeIf {
                !ahora.clockedIn && !it.autoClockOut && antes.clockInTime != null && it.clockInTime == antes.clockInTime
            }
            turno?.clockOutTime?.let { Checada.YaEstaba(it, turno.clockInTime) }
        }

    private suspend fun <T> checar(
        accion: suspend (pin: String, huella: HuellaDelPin?) -> Result<T>,
        yaEstaba: (antes: StaffData, ahora: StaffData) -> Checada.YaEstaba?,
    ): Result<Checada<T>> {
        val antes = staffData
        val r = conSuPin(accion)
        val rechazo = r.exceptionOrNull() as? ErrorDelServidor
        if (r.isSuccess || antes == null || rechazo?.status != 400 || rechazo.code != null) return r.map { Checada.Nueva(it) }
        val ahora = ocupado { repository.identifyStaff(pinDeLasAcciones, dedoDeLasAcciones.huellaDelPin()) }.getOrNull()
            ?.takeIf { it.id == antes.id } ?: return r.map { Checada.Nueva(it) }
        staffData = ahora   // el botón dice lo que el SERVIDOR tiene, también si no fue esta caja
        val ya = yaEstaba(antes, ahora) ?: return r.map { Checada.Nueva(it) }
        error = null
        return Result.success(ya)
    }

    /** Un toque o una tecla en la hoja: reinicia la cuenta de [volverAlInicioSinTocar]. */
    fun tocaron() {
        toques.value++
    }

    /**
     * Con alguien identificado, [SIN_TOCAR_MS] sin tocar nada regresa al teclado, como un kiosco: «Hola, X» se quedó abierto una hora
     * y otra persona podía marcar por él. No cuenta mientras espera al SERVIDOR (al contestar, la cuenta empieza otra vez). Corre
     * mientras la hoja esté abierta; [alVolver] limpia lo que la hoja guarda aparte (la nota).
     */
    suspend fun volverAlInicioSinTocar(alVolver: () -> Unit) {
        toques.collectLatest {
            delay(SIN_TOCAR_MS)
            if (enCurso == 0 && pantalla != TimeClockScreen.PIN_ENTRY) {
                empezarDeNuevo()
                alVolver()
            }
        }
    }

    private val toques = MutableStateFlow(0L)
    private var enCurso = 0

    private suspend fun <R> ocupado(peticion: suspend () -> R): R {
        enCurso++
        try {
            return peticion()
        } finally {
            enCurso--
            tocaron()
        }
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

/** Sin tocar nada, el checador vuelve al teclado tras esto (T2). */
internal const val SIN_TOCAR_MS = 60_000L

/** Lo que dejó una Entrada o una Salida. */
internal sealed interface Checada<out T> {
    /** Se registró con esta petición. */
    data class Nueva<T>(val valor: T) : Checada<T>

    /** El SERVIDOR ya la tenía (se perdió la respuesta de un intento anterior): su hora, ISO; en la Salida, también la de su entrada. */
    data class YaEstaba(val horaIso: String, val entradaIso: String? = null) : Checada<Nothing>
}
