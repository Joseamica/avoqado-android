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
import com.avoqado.pos.timeclock.data.SinRespuesta
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.timeclock.data.model.LastEntryPayload
import com.avoqado.pos.timeclock.data.model.StaffData
import com.avoqado.pos.timeclock.data.model.horasNetas
import java.time.Instant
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
    /** ISO del SERVIDOR → «HH:mm» del negocio (null si no se puede leer). */
    private val horaDelNegocio: (String) -> String? = { null },
    private val reloj: () -> Instant = Instant::now,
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
     * La Entrada. Ante un 400 sin `code` («Ya tienes entrada registrada») se relee a la persona y la hoja se pone al día (botones y
     * «Entrada: HH:mm»). Sólo es ÉXITO si esta hoja tuvo antes un intento de Entrada SIN respuesta y el turno abierto nació en ese
     * intento (empezó ≥ su hora − [MARGEN_DEL_INTENTO_MS]): la respuesta se perdió y la entrada sí quedó (W3, hz:45c542ef:D1). Si
     * no, el 400 se dice tal cual: la entrada la marcó otra caja. Nunca se manda otra entrada.
     */
    suspend fun <T> checarEntrada(accion: suspend (pin: String, huella: HuellaDelPin?) -> Result<T>): Result<Checada<T>> =
        checar(TipoDeChecada.ENTRADA, { pin, huella, _ -> accion(pin, huella) }) { _, ahora, duda ->
            val inicio = ahora.clockInTime?.takeIf { ahora.clockedIn }
            inicio?.takeIf { duda != null && nacioEnElIntento(it, duda) }?.let { Checada.YaEstaba(it) }
        }

    /**
     * La Salida, con el turno que enseña la hoja ([StaffData.entryId], W2): si ya no es el abierto, el SERVIDOR no cierra nada (409
     * `TURNO_YA_CERRADO`) y la hoja relee y enseña lo que hay, con «Ese turno ya se cerró a las HH:mm». Sólo es ÉXITO si esta hoja
     * tuvo antes una Salida de ESE turno sin respuesta, y ese turno se cerró después de ese intento y no por la regla de «salida
     * olvidada» (W3).
     */
    suspend fun <T> checarSalida(accion: suspend (pin: String, huella: HuellaDelPin?, turno: String?) -> Result<T>): Result<Checada<T>> =
        checar(TipoDeChecada.SALIDA, accion) { antes, ahora, duda ->
            val turno = ahora.lastEntry?.takeIf { !ahora.clockedIn && esElTurno(antes, it) && !it.autoClockOut }
            val salida = turno?.clockOutTime?.takeIf { duda != null && duda.turno == antes.entryId && nacioEnElIntento(it, duda) }
            salida?.let { Checada.YaEstaba(it, turno.totalHours.horasNetas()) }
        }

    private suspend fun <T> checar(
        tipo: TipoDeChecada,
        accion: suspend (pin: String, huella: HuellaDelPin?, turno: String?) -> Result<T>,
        yaEstaba: (antes: StaffData, ahora: StaffData, duda: IntentoEnDuda?) -> Checada.YaEstaba?,
    ): Result<Checada<T>> {
        val antes = staffData
        val turno = antes?.entryId
        val hora = reloj()
        val r = conSuPin { pin, huella -> accion(pin, huella, turno) }
        val falla = r.exceptionOrNull()
        if (r.isSuccess) intentoEnDuda = null
        if (falla is SinRespuesta || (falla as? ErrorDelServidor)?.status?.let { it >= 500 } == true) {
            intentoEnDuda = IntentoEnDuda(tipo, turno, hora)
        }
        val rechazo = falla as? ErrorDelServidor
        val releer = rechazo != null && (rechazo.status == 400 && rechazo.code == null || rechazo.code == TURNO_YA_CERRADO)
        if (antes == null || !releer) return r.map { Checada.Nueva(it) }
        val ahora = ocupado { repository.identifyStaff(pinDeLasAcciones, dedoDeLasAcciones.huellaDelPin()) }.getOrNull()
            ?.takeIf { it.id == antes.id } ?: return r.map { Checada.Nueva(it) }
        staffData = ahora   // el botón dice lo que el SERVIDOR tiene, también si no fue esta caja
        val duda = intentoEnDuda?.takeIf { it.tipo == tipo }
        intentoEnDuda = null
        yaEstaba(antes, ahora, duda)?.let {
            error = null
            return Result.success(it)
        }
        if (rechazo?.code == TURNO_YA_CERRADO) {
            val cierre = ahora.lastEntry?.takeIf { esElTurno(antes, it) }?.clockOutTime?.let(horaDelNegocio)
            error = cierre?.let { "Ese turno ya se cerró a las $it." } ?: rechazo.message
        }
        return r.map { Checada.Nueva(it) }
    }

    /** El turno cerrado es el que la hoja enseñaba: por su id; con un SERVIDOR que no manda ids, por su hora de entrada. */
    private fun esElTurno(antes: StaffData, cerrado: LastEntryPayload): Boolean =
        if (antes.entryId != null) cerrado.id == antes.entryId else antes.clockInTime != null && cerrado.clockInTime == antes.clockInTime

    private fun nacioEnElIntento(horaIso: String, duda: IntentoEnDuda): Boolean {
        val hora = runCatching { Instant.parse(horaIso) }.getOrNull() ?: return false
        return !hora.isBefore(duda.hora.minusMillis(MARGEN_DEL_INTENTO_MS))
    }

    /** El último intento de esta hoja que salió sin respuesta (el SERVIDOR pudo registrarlo). Se olvida al contestar o con otra persona. */
    private var intentoEnDuda: IntentoEnDuda? = null

    private class IntentoEnDuda(val tipo: TipoDeChecada, val turno: String?, val hora: Instant)

    private enum class TipoDeChecada { ENTRADA, SALIDA }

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
        intentoEnDuda = null
        pantalla = TimeClockScreen.PIN_ENTRY
    }
}

/** Sin tocar nada, el checador vuelve al teclado tras esto (T2). */
internal const val SIN_TOCAR_MS = 60_000L

/** Holgura entre el reloj de la caja y el del SERVIDOR al decidir si un turno nació en el intento sin respuesta (W3). */
internal const val MARGEN_DEL_INTENTO_MS = 120_000L

/** El SERVIDOR no cerró nada: el turno que mandó la hoja ya no es el abierto (W2). */
internal const val TURNO_YA_CERRADO = "TURNO_YA_CERRADO"

/** Lo que dejó una Entrada o una Salida. */
internal sealed interface Checada<out T> {
    /** Se registró con esta petición. */
    data class Nueva<T>(val valor: T) : Checada<T>

    /** El SERVIDOR ya la tenía (se perdió la respuesta de un intento de esta hoja): su hora, ISO; en la Salida, sus horas netas. */
    data class YaEstaba(val horaIso: String, val horas: Double? = null) : Checada<Nothing>
}
