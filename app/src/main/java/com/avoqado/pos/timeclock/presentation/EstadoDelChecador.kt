package com.avoqado.pos.timeclock.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.dactilar.HuellaDelPin
import com.avoqado.pos.dactilar.QuienEntro
import com.avoqado.pos.dactilar.huellaDelPin
import com.avoqado.pos.timeclock.data.DESCANSO_PIDE_INTERNET
import com.avoqado.pos.timeclock.data.ErrorDelServidor
import com.avoqado.pos.timeclock.data.NO_TE_CONOCE_SIN_INTERNET
import com.avoqado.pos.timeclock.data.PideInternet
import com.avoqado.pos.timeclock.data.SinRespuesta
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
 * - Sin internet (hz:45c542ef:D4) la reconoce la caja ([StaffData.sinInternet]) y lo que checa se guarda aquí. Si el SERVIDOR lo rechaza con
 *   la persona todavía enfrente, la hoja se lo dice como siempre y lo quita de la fila; si ya es de otra persona, sigue su curso.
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
) {
    var pantalla by mutableStateOf(TimeClockScreen.PIN_ENTRY)
    /** Lo tecleado. El PIN de la cajita nunca pasa por aquí: no se pinta. */
    var pin by mutableStateOf("")
    var staffData by mutableStateOf<StaffData?>(null)
    private var renglon by mutableStateOf<String?>(null)
    /** El renglón de abajo. Quien lo escribe lo vuelve un aviso de error; la relectura y «sin confirmar» lo marcan [neutro]. */
    var error: String?
        get() = renglon
        set(valor) {
            renglon = valor
            neutro = false
        }
    /** El renglón dice lo que el SERVIDOR tiene (la relectura): va en el color neutro, no en el de error. */
    /** El renglón no es un error: dice lo que el SERVIDOR tiene o que algo quedó sin confirmar. Va en el color neutro. */
    var neutro by mutableStateOf(false)
        private set

    /**
     * La última Entrada o Salida se quedó sin respuesta (silencio o 5xx, W9 · Codex r4): el SERVIDOR pudo guardarla. La línea de
     * estado dice «Sin confirmar» en vez de presentar lo de antes como actual; el siguiente toque, con su 400/409, relee.
     */
    var sinConfirmar by mutableStateOf(false)
        private set

    /** Cambia cada vez que la hoja se queda con otra persona o sin nadie: una relectura de un intento viejo se descarta (W8). */
    private var intento = 0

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
        val r = ocupado { repository.identifyStaff(confirmado, dedo.huellaDelPin()) }.let { r ->
            // Sin internet nadie más comprueba que ese PIN siga siendo del dedo.
            val ajeno = dedo is DelDedo.MandarPin && r.getOrNull()?.let { it.sinInternet && it.id != dedo.huella.staffId } == true
            if (ajeno) Result.failure(SinRespuesta(NO_TE_CONOCE_SIN_INTERNET)) else r
        }
        r.onSuccess {
            staffData = it
            sinConfirmar = false
            intento++
            pinDeLasAcciones = confirmado
            dedoDeLasAcciones = dedo
            pantalla = TimeClockScreen.IDENTIFIED
        }.onFailure {
            error = it.message ?: "PIN incorrecto"
            neutro = it is SinRespuesta
            pin = ""
        }
        alContestar(dedo, confirmado, r.getOrNull()?.takeUnless { it.sinInternet }?.let { QuienEntro.Staff(it.id) }, r)
    }

    /**
     * Una acción de quien se identificó, con su PIN y su huella. Si falla, [error] ya dice por qué. Si mientras esperaba la hoja cambió
     * de persona o volvió al teclado (W8), su resultado no se pinta: devuelve [Descartada] (sin acuse) y no toca a quien sigue; la
     * cajita del dedo sí recibe la respuesta (un `HUELLA_PIN_VIEJO` suelta ese PIN igual).
     */
    suspend fun <T> conSuPin(accion: suspend (pin: String, huella: HuellaDelPin?) -> Result<T>): Result<T> {
        error = null
        val pinUsado = pinDeLasAcciones
        val dedo = dedoDeLasAcciones
        val esteIntento = intento
        val r = ocupado { accion(pinUsado, dedo.huellaDelPin()) }
        val vigente = intento == esteIntento
        if (vigente) r.onFailure { error = it.message }
        alContestar(dedo, pinUsado, null, r, vigente)
        return if (vigente) r else Result.failure(Descartada())
    }

    /**
     * La Entrada. Tras un rechazo del SERVIDOR (400), la hoja relee a la persona, se pone al día y dice SÓLO lo que el SERVIDOR
     * tiene (W3', hz:45c542ef:D1): «Ya tienes entrada desde las HH:mm.» si la tiene; si no, el aviso de este intento. Nunca dice que la
     * registró este toque (pudo ser otra caja) y nunca manda otra entrada. Si estaba en «Foto de entrada», vuelve a la persona.
     */
    suspend fun <T> checarEntrada(accion: suspend (pin: String, huella: HuellaDelPin?) -> Result<T>): Result<T> =
        checar("tu entrada", { pin, huella, _ -> accion(pin, huella) }) { _, ahora, _ ->
            val desde = ahora.clockInTime?.let(horaDelNegocio)
            when {
                !ahora.clockedIn -> null
                desde != null -> "Ya tienes entrada desde las $desde."
                else -> "Ya tienes entrada."
            }
        }

    /**
     * La Salida, con el turno que enseña la hoja ([StaffData.entryId], W2): si ya no es el abierto, el SERVIDOR no cierra nada (409
     * `TURNO_YA_CERRADO`). Tras un rechazo del SERVIDOR (400/409), relee y, si ese turno ya no está abierto, dice cuándo se cerró
     * («Tu último turno se cerró a las HH:mm.», o la hora del 409), nunca «Salida registrada» (W3').
     */
    suspend fun <T> checarSalida(accion: suspend (pin: String, huella: HuellaDelPin?, turno: String?) -> Result<T>): Result<T> =
        checar("tu salida", accion) { antes, ahora, rechazo ->
            if (ahora.clockedIn && esElTurno(antes, ahora.entryId, ahora.clockInTime)) return@checar null   // sigue abierto: no pasó nada
            val ultimo = ahora.lastEntry?.takeIf { !ahora.clockedIn && esElTurno(antes, it.id, it.clockInTime) }?.clockOutTime?.let(horaDelNegocio)
            val delRechazo = rechazo?.clockOutTime?.let(horaDelNegocio)
            when {
                ultimo != null -> "Tu último turno se cerró a las $ultimo."
                delRechazo != null -> "Ese turno ya se cerró a las $delRechazo."
                rechazo?.code == ENTRADA_NO_ENCONTRADA -> null   // no se cerró: no existe
                else -> "Ese turno ya se cerró."
            }
        }

    /** El toque de «Iniciar descanso»: reintentarlo sin respuesta manda la misma, y el SERVIDOR no abre otro (Codex c5 #5). */
    var llaveDelDescanso = ""
        private set

    /**
     * «Iniciar descanso», lo único que pide internet. A quien reconoció la caja sin él se le vuelve a preguntar al SERVIDOR: si ya volvió,
     * la hoja se pone al día y sigue; si no, lo dice antes de hacerla elegir cuál.
     */
    suspend fun elegirDescanso() {
        error = null
        val antes = staffData ?: return
        if (antes.sinInternet) {
            val esteIntento = intento
            val r = ocupado { repository.identifyStaff(pinDeLasAcciones, dedoDeLasAcciones.huellaDelPin()) }
            if (intento != esteIntento) return
            val ahora = r.getOrNull()?.takeIf { it.id == antes.id }
            if (ahora == null || ahora.sinInternet) {
                val rechazo = r.exceptionOrNull() as? ErrorDelServidor
                error = rechazo?.message ?: DESCANSO_PIDE_INTERNET
                neutro = rechazo == null
                return
            }
            staffData = ahora
            if (!ahora.clockedIn || ahora.onBreak) return   // el botón ya dice lo que le toca
        }
        llaveDelDescanso = java.util.UUID.randomUUID().toString()
        pantalla = TimeClockScreen.BREAK_SELECTION
    }

    /** Empezar (pide internet: [PideInternet]) o terminar el descanso. Tras un rechazo relee: el botón dice lo que el SERVIDOR tiene. */
    suspend fun <T> checarDescanso(accion: suspend (pin: String, huella: HuellaDelPin?) -> Result<T>): Result<T> =
        checar("tu descanso", { pin, huella, _ -> accion(pin, huella) }) { antes, ahora, _ ->
            if (!antes.onBreak && ahora.onBreak) "Ya estás en descanso." else null
        }

    /**
     * [verdad]: lo que dice la hoja con lo que el SERVIDOR tiene ahora (null = el aviso de este intento); recibe su rechazo.
     *
     * W9 (hz:45c542ef:D1): sólo relee tras un rechazo CON respuesta del SERVIDOR (400 sin código, `TURNO_YA_CERRADO` o lo que se había
     * guardado en la caja). Tras silencio o
     * 5xx se dice el aviso de siempre y no sale otra petición (otra espera y otro intento del límite de PIN); el siguiente toque, si
     * trae su 400/409, relee. W8: la respuesta sólo se aplica si la hoja sigue en el mismo intento (misma persona, sin «Cambiar
     * usuario», sin volver al teclado); si no, se descarta en silencio.
     */
    private suspend fun <T> checar(
        que: String,
        accion: suspend (pin: String, huella: HuellaDelPin?, turno: String?) -> Result<T>,
        verdad: (antes: StaffData, ahora: StaffData, rechazo: ErrorDelServidor?) -> String?,
    ): Result<T> {
        val antes = staffData
        val r = conSuPin { pin, huella -> accion(pin, huella, antes?.entryId) }
        val falla = r.exceptionOrNull() ?: return r
        val rechazo = falla as? ErrorDelServidor
        if (falla is PideInternet) {
            neutro = true
            return r
        }
        if (falla is SinRespuesta || (rechazo?.status ?: 0) >= 500) {
            val inicio = if (falla is SinRespuesta) "Sin conexión: no" else "No"
            // Sin nombrar un botón (Codex r5): en «Foto de entrada» el que hay es otro. Reintentar no duplica: si ya quedó, sale el 400/409 y se relee.
            error = "$inicio se pudo confirmar $que. Inténtalo otra vez: si ya quedó, no se repite."
            neutro = true
            sinConfirmar = true
            return r
        }
        rechazo?.llave?.let { repository.olvidarChecada(it) }   // ya se le está diciendo; antes de releer, o la hoja la seguiría contando
        val releer = (rechazo?.status == 400 && rechazo?.code == null) || rechazo?.code == TURNO_YA_CERRADO || rechazo?.llave != null
        if (antes == null || !releer) return r
        val esteIntento = intento
        val ahora = ocupado { repository.identifyStaff(pinDeLasAcciones, dedoDeLasAcciones.huellaDelPin()) }.getOrNull()
        if (intento != esteIntento) return r
        if (ahora == null || ahora.id != antes.id) {
            // Sin relectura, el 409 ya trae la hora en que se cerró ese turno.
            rechazo?.clockOutTime?.let(horaDelNegocio)?.let {
                error = "Ese turno ya se cerró a las $it."
                neutro = true
            }
            return r
        }
        sinConfirmar = false
        staffData = ahora   // el botón dice lo que el SERVIDOR tiene, también si no fue esta caja
        val yaNoToca = when (pantalla) {
            TimeClockScreen.SELFIE -> ahora.clockedIn
            TimeClockScreen.BREAK_SELECTION -> true   // volver a elegirlo ya es otro toque ([llaveDelDescanso])
            else -> false
        }
        if (yaNoToca) pantalla = TimeClockScreen.IDENTIFIED
        verdad(antes, ahora, rechazo)?.let {
            error = it
            neutro = true
        }
        return r
    }

    /** El turno ([id], [inicio]) es el que la hoja enseñaba: por su id; con un SERVIDOR que no manda ids, por su hora de entrada. */
    private fun esElTurno(antes: StaffData, id: String?, inicio: String?): Boolean =
        if (antes.entryId != null) id == antes.entryId else antes.clockInTime != null && inicio == antes.clockInTime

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
    private suspend fun alContestar(dedo: DelDedo?, pinUsado: String, entro: QuienEntro?, r: Result<*>, vigente: Boolean = true) {
        val code = (r.exceptionOrNull() as? ErrorDelServidor)?.code
        if (code == DedoAPin.HUELLA_PIN_VIEJO && vigente) olvidarA()
        if (venueId != null) dedoAPin?.alContestar(venueId, dedo, pinUsado, entro, code, alcance)
    }

    /** De vuelta al teclado, sin nadie identificado: ni su PIN ni su huella se quedan. */
    private fun olvidarA() {
        intento++
        sinConfirmar = false
        pin = ""
        pinDeLasAcciones = ""
        dedoDeLasAcciones = null
        staffData = null
        pantalla = TimeClockScreen.PIN_ENTRY
    }
}

/** La respuesta llegó cuando la hoja ya era de otra persona o del teclado (W8): no se pinta nada. */
internal class Descartada : Exception()

/** Sin tocar nada, el checador vuelve al teclado tras esto (T2). */
internal const val SIN_TOCAR_MS = 60_000L

/** El SERVIDOR no cerró nada: el turno que mandó la hoja ya no es el abierto (W2). */
internal const val TURNO_YA_CERRADO = "TURNO_YA_CERRADO"

/** El SERVIDOR no tiene el turno del que habla la checada. */
private const val ENTRADA_NO_ENCONTRADA = "ENTRADA_NO_ENCONTRADA"
