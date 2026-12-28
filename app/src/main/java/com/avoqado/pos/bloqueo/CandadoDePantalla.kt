package com.avoqado.pos.bloqueo

import android.os.SystemClock
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.dactilar.HuellaDelPin
import com.avoqado.pos.dactilar.QuienEntro
import com.avoqado.pos.dactilar.huellaDelPin
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.timeclock.data.NO_TE_CONOCE_SIN_INTERNET
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Lo que contestó el SERVIDOR a `screen-unlock` o a `screen-lock/learn`. */
sealed interface RespuestaDelServidor {
    /** `UNLOCKED` (o 200 de `learn`): es el PIN de quien tiene la sesión. */
    data class Abierto(val pinVersion: String?) : RespuestaDelServidor
    /** `SWITCHED`: entró otra persona; su sesión y su verificador YA quedaron instalados con el código de «Cambiar usuario». */
    data class Entro(val nombre: String?) : RespuestaDelServidor
    /** 422 `PIN_INCORRECTO`. */
    data object Incorrecto : RespuestaDelServidor
    /** 429, 403 y cualquier otra respuesta: se dice tal cual y el verificador viejo NO abre. */
    data class Mensaje(val texto: String, val code: String? = null) : RespuestaDelServidor
    /** Sin red, DNS, plazo vencido o 5xx: el verificador viejo de la titular sí abre. */
    data object SinRespuesta : RespuestaDelServidor
    /** Sin respuesta, y ya van varios PIN que nadie conoce en este aparato: no se revisa ninguno durante [ms] (hz:45c542ef:D4). */
    data class Espera(val ms: Long) : RespuestaDelServidor
}

/**
 * Quién puede entrar por el que tiene la caja (hz:45c542ef:D4). [frenan]: lo que no deja entrar a nadie más. [conservar]: queda algo por subir de
 * quien sale, así que conserva su sesión hasta que suba.
 */
data class ParaElRelevo(val frenan: Int = 0, val conservar: Boolean = false)

/** Lo que el candado lee y pide afuera: el disco, la sesión y el SERVIDOR. La real es [FuenteRealDelCandado]. */
interface FuenteDelCandado {
    fun ajuste(): AjusteDelBloqueo
    fun sesion(): SesionDelCandado?
    /** La generación de la sesión en memoria: una respuesta que salió con otra ya no escribe. */
    fun sello(): Long
    fun nombre(): String
    fun pinDeLaSesion(): PinDeLaSesion?
    fun verificador(): VerificadorDePin?
    /** Guarda [v] (y su versión como la última de la sesión) sólo si la sesión sigue siendo la de [sello]. */
    fun guardarVerificador(sello: Long, v: VerificadorDePin): Boolean
    /** Corre [efecto] sólo si [version] no es más vieja que la vigente de [sid], en un solo paso con quien guarda la versión. */
    fun siLaVersionSigue(sid: String, version: String, efecto: () -> Unit): Boolean
    fun intentos(): IntentosDelCandado?
    fun guardarIntentos(i: IntentosDelCandado)
    /** Intentos con la terminal, cobros con saldo y efectivo interrumpido sin desenlace en disco. */
    suspend fun cobrosSinDesenlace(): Int
    /** La máquina de efectivo con una venta apartada, un folio en curso o diciendo que cobra. Se detecta SIEMPRE. */
    suspend fun maquinaCobrando(): Boolean
    /** El de «Cambiar usuario» de Más. */
    suspend fun paraElRelevo(): ParaElRelevo
    /** La preparación de «Cambiar usuario» de hoy (subir la merma con la sesión actual). */
    suspend fun prepararRelevo()
    /**
     * [huella]: el PIN vino de la cajita y sólo vale como esa persona (hz:45c542ef:D1), si [laCajitaSigue] teniéndolo. `null` = lo tecleado de
     * siempre. [conservar]: ver [ParaElRelevo].
     */
    suspend fun destapar(pin: String, puedeRelevo: Boolean, huella: HuellaDelPin?, conservar: Boolean, laCajitaSigue: (() -> Boolean)?): RespuestaDelServidor
    /** Hay red y el SERVIDOR contesta: con el dedo, se le pregunta primero a él (hz:45c542ef:D1, Codex plan-c-r3 #3). */
    fun enLinea(): Boolean
    suspend fun aprender(pin: String): RespuestaDelServidor
    /** Lo que hace «Cambiar usuario» de hoy al entrar otra persona (modo, complementos, avisos de mesa). */
    suspend fun alEntrarOtraPersona()
}

data class EstadoDelCandado(
    val armado: Armado = Armado.APAGADO,
    val tapada: Boolean = false,
    /** Arranque en frío con el candado armado: la pantalla de arranque sigue hasta saber si todo es reposo. */
    val cubriendoArranque: Boolean = false,
    /** Quien tiene la sesión («Ahora está a nombre de …»). */
    val nombre: String = "",
    /** «Por ahora sólo entra {nombre}: hay N operaciones sin enviar». */
    val avisoDelRelevo: String? = null,
    val error: String? = null,
    val enviando: Boolean = false,
    val esperaSegundos: Int = 0,
)

enum class ResultadoDelDestape { ABIERTA, ENTRO_OTRA_PERSONA, SIGUE_TAPADA }

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b, bloqueo-final.md). Tapa la ventana del POS del personal tras N minutos en reposo sin que
 * nadie la toque; la titular destapa con su PIN al instante (con o sin red) y otra persona entra con el «Cambiar usuario» de hoy.
 * El candado no guarda operaciones: si muere el proceso, al reabrir decide otra vez ([decidirArranque]).
 */
@Singleton
class CandadoDePantalla internal constructor(
    private val fuente: FuenteDelCandado,
    /** Monotónico (cuenta el tiempo en segundo plano y con la pantalla apagada). */
    private val reloj: () -> Long,
    /** La hora de pared: la espera de 30 s se guarda en disco y sobrevive a reiniciar. */
    private val pared: () -> Long,
    /** PBKDF2 fuera del hilo principal. */
    private val pesado: CoroutineDispatcher = Dispatchers.Default,
    /** hz:45c542ef:D1: lo que el dedo hace con la respuesta (guardar su PIN la «Primera vez», olvidarlo si ya no es suyo). */
    private val dedoAPin: DedoAPin? = null,
    /** Vive lo que el candado: vigila, y el olvido de un PIN viejo no muere al destaparse la pantalla. */
    private val alcance: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    @Inject constructor(fuente: FuenteRealDelCandado, dedoAPin: DedoAPin) :
        this(fuente, SystemClock::elapsedRealtime, System::currentTimeMillis, dedoAPin = dedoAPin)

    private val _estado = MutableStateFlow(EstadoDelCandado())
    val estado: StateFlow<EstadoDelCandado> = _estado.asStateFlow()

    private val reposo = RelojDelReposo(reloj)
    private var arranqueDecidido = false
    @Volatile private var sidVisto: String? = null

    /** Alguien tocó la ventana del POS o tecleó: el reloj vuelve a empezar. */
    fun actividad(dedoPuesto: Boolean? = null) {
        if (dedoPuesto != null) this.dedoPuesto = dedoPuesto
        ultimoToque = reloj()
        reposo.actividad()
    }

    @Volatile private var ultimoToque = reloj()
    @Volatile private var dedoPuesto = false

    /** Nadie ha tocado la caja en [ms]: lo que recorre la pantalla puede salir sin caer debajo de un dedo (hz:9a208117:D1). */
    fun quietaPor(ms: Long): Boolean = !dedoPuesto && reloj() - ultimoToque >= ms

    private var vigilando: Job? = null

    /**
     * Empieza a vigilar, una sola vez por proceso, en su propio alcance (no en la composición: un ciclo infinito ahí no deja que la
     * pantalla quede «quieta» en las pruebas, y girar la tablet lo reiniciaría). Lo llama la raíz de la app al componerse.
     */
    @Synchronized
    fun arrancar() {
        if (vigilando != null) return
        vigilando = alcance.launch { vigilar() }
    }

    /** Decide el arranque (una vez por proceso) y luego revisa cada segundo. */
    suspend fun vigilar() {
        decidirArranque()
        while (true) {
            tic()
            delay(1_000)
        }
    }

    /**
     * Arranque en frío con el candado armado: la pantalla de arranque se queda hasta que se conoce la ruta restaurada (Codex bloqueo r1
     * #3: sin tiempo fijo). La caja la publica cuando ya compuso la pestaña restaurada, y con ella lo de dentro (ventanas, paneles,
     * capturas y el cobro abierto se componen antes); el carrito vive en memoria y no sobrevive al proceso, así que su saldo ya se
     * conoce, y los cobros en disco se leen aquí. Si todo es reposo (las ventanas no cuentan: ver abajo), arranca tapada; si no, normal y
     * el reloj espera.
     */
    internal suspend fun decidirArranque() {
        if (arranqueDecidido) return
        arranqueDecidido = true
        // Hasta aquí los avisos que se abren solos esperan (hz:d1835da2:D1): si arranca tapada siguen esperando, porque [tapar] marca la
        // caja antes de este `finally`; por cualquier otro camino, incluso si algo truena, salen.
        try {
            val sesion = fuente.sesion()
            sidVisto = sesion?.sid
            if (armadoAhora(sesion) != Armado.ARMADO) return
            _estado.update { it.copy(cubriendoArranque = true) }
            try {
                // ponytail: tope de seguridad para no dejar la pantalla de arranque para siempre si la caja nunca se compone; pasado el
                // tope arranca normal y el reloj espera al reposo.
                withTimeoutOrNull(TOPE_DEL_ARRANQUE_MS) { PantallaDelPos.rutaConocida.first { it } } ?: return
                // Una ventana aquí no es trabajo de nadie (hz:d1835da2:D1, Codex r1 #1-#3): la pantalla de arranque tapa la caja, así que
                // la abrió sola la app («La mesa se borró del plano», el teclado del gerente por un 403, «No se pudo guardar»). Lo que sí
                // queda a medias tras reabrir (cobro, abono, cobros en disco, máquina) sigue contando; lo restaurado queda bajo el candado.
                val listo = suspend { armadoAhora(fuente.sesion()) == Armado.ARMADO && enReposo(senales().copy(ventanasAbiertas = 0)) }
                if (listo()) tapar(listo)
            } finally {
                _estado.update { it.copy(cubriendoArranque = false) }
            }
        } finally {
            PantallaDelPos.marcarArranqueDecidido()
        }
    }

    internal suspend fun tic() {
        val sesion = fuente.sesion()
        if (sesion?.sid != sidVisto) {
            // Otra sesión (entró otra persona, se cerró, cambió de sucursal): lo de la anterior no tapa a la nueva.
            sidVisto = sesion?.sid
            quitar()
            reposo.actividad()
        }
        val a = armadoAhora(sesion)
        val nombre = fuente.nombre()
        if (a != Armado.ARMADO) {
            // Se quita solo: el ajuste se apagó o la persona ya no tiene PIN (llegan por la huella).
            if (_estado.value.tapada) quitar()
            reposo.actividad()
            _estado.update { it.copy(armado = a, nombre = nombre) }
            return
        }
        if (_estado.value.tapada) {
            val aviso = avisoDelRelevo(nombre)
            val segundos = esperaRestante(sesion)
            _estado.update {
                // Al terminar la espera se quita su aviso: el teclado vuelve a estar listo.
                val error = if (it.esperaSegundos > 0 && segundos == 0) null else it.error
                it.copy(armado = a, nombre = nombre, avisoDelRelevo = aviso, esperaSegundos = segundos, error = error)
            }
            return
        }
        _estado.update { it.copy(armado = a, nombre = nombre) }
        val minutos = fuente.ajuste().minutos
        val listo = suspend { reposo.tic(enReposo(senales()), minutos) }
        if (listo()) tapar(listo)
    }

    /**
     * «Entrar» en el teclado del candado. Una petición por envío; mientras va, el teclado espera.
     *
     * hz:45c542ef:D1, con [dedo]: lo tecleado tras una «Primera vez» va como hoy (entra quien diga el PIN) y, si entra la persona del
     * dedo, su PIN queda en la cajita. El PIN de la cajita (`MandarPin`) sólo se revisa con el verificador de aquí si es de la titular,
     * y con red va primero al SERVIDOR con su huella: él sabe si ese PIN sigue siendo suyo (Codex plan-c-r3 #3). Su rechazo nunca suma
     * a la espera: no es un PIN que alguien esté adivinando.
     */
    suspend fun destapar(pin: String, dedo: DelDedo? = null): ResultadoDelDestape {
        val actual = _estado.value
        if (!actual.tapada || actual.enviando) return ResultadoDelDestape.SIGUE_TAPADA
        val sesion = fuente.sesion() ?: return ResultadoDelDestape.SIGUE_TAPADA
        // Tras 3 PIN que el SERVIDOR rechazó (422), 30 s sin revisar NINGÚN PIN, tampoco el de la titular, como un celular.
        // Sin red los cuenta la memoria de la caja, junto con los del checador y «Cambiar usuario» (hz:45c542ef:D4).
        // ponytail: con un SERVIDOR anterior esa memoria está vacía y sin red no suman, como antes; se cierra solo al publicarlo.
        val segundos = esperaRestante(sesion)
        if (segundos > 0) {
            _estado.update { it.copy(error = textoDeEspera(segundos), esperaSegundos = segundos) }
            return ResultadoDelDestape.SIGUE_TAPADA
        }
        val sello = fuente.sello()
        _estado.update { it.copy(enviando = true, error = null) }
        try {
            val deLaCajita = dedo as? DelDedo.MandarPin
            val v = fuente.verificador()
            // PBKDF2 una sola vez por envío: lo usan el paso 1 (vigente) y el 3 (viejo, sin respuesta). El PIN de la cajita de OTRA
            // persona nunca se revisa contra el de la titular.
            val esDeLaTitular = (deLaCajita == null || deLaCajita.huella.staffId == sesion.staffId) &&
                v != null && v.esDe(sesion) && withContext(pesado) { v.coincide(pin) }
            // 1. El verificador vigente abre sin red: el PIN de la titular nunca sale del aparato. Con el PIN de la cajita, sólo sin red.
            // Abrir va en un solo paso con quien guarda la versión: si la huella acaba de traer una nueva, ya no abre aquí y se pregunta
            // al SERVIDOR (Codex bloqueo r5).
            if (esDeLaTitular && (deLaCajita == null || !fuente.enLinea()) &&
                estadoDelVerificador(v, sesion, versionDe(sesion)) == EstadoDelVerificador.VIGENTE
            ) {
                if (deLaCajita != null) return abrirConLaCajita(sesion, deLaCajita, v!!)
                var abierta: ResultadoDelDestape? = null
                fuente.siLaVersionSigue(sesion.sid, v!!.pinVersion) { abierta = abrir(sesion) }
                abierta?.let { return conElDedo(sesion, dedo, pin, sesion.staffId, it) }
            }
            // 2. El SERVIDOR, con la MISMA preparación de «Cambiar usuario» antes de un posible relevo. Con la huella de la titular el
            // SERVIDOR nunca releva: ni se cuenta lo sin enviar ni se prepara (sólo la hacía esperar).
            val conSuHuella = deLaCajita != null && deLaCajita.huella.staffId == sesion.staffId
            val relevo = if (conSuHuella) ParaElRelevo() else fuente.paraElRelevo()
            val pendientes = if (conSuHuella) 0 else relevo.frenan + fuente.cobrosSinDesenlace()
            val puedeRelevo = !conSuHuella && pendientes == 0
            if (puedeRelevo && !relevo.conservar) fuente.prepararRelevo()
            val laCajitaSigue: (() -> Boolean)? = deLaCajita?.let { d -> { dedoAPin?.sigueGuardado(sesion.venueId, d) == true } }
            return when (val r = fuente.destapar(pin, puedeRelevo, dedo.huellaDelPin(), relevo.conservar, laCajitaSigue)) {
                is RespuestaDelServidor.Abierto -> {
                    val nuevo = r.pinVersion?.let { version -> withContext(pesado) { VerificadorDePin.crear(pin, sesion, version) } }
                    // Calculado con un PIN más viejo que el que ya trajo la huella (lo cambiaron mientras viajaba o mientras se calculaba
                    // el verificador): no destapa. Comparar y abrir van en un solo paso con quien guarda la versión (Codex bloqueo r2, r3 y
                    // r4). Se dice «PIN incorrecto» sin sumar a la espera, porque el SERVIDOR no lo rechazó.
                    val version = r.pinVersion ?: return conElDedo(sesion, dedo, pin, sesion.staffId, abrir(sesion))
                    var resultado = ResultadoDelDestape.SIGUE_TAPADA
                    val sigue = fuente.siLaVersionSigue(sesion.sid, version) {
                        nuevo?.let { fuente.guardarVerificador(sello, it) }
                        resultado = abrir(sesion)
                    }
                    if (!sigue) _estado.update { it.copy(error = PIN_INCORRECTO) }
                    conElDedo(sesion, dedo, pin, sesion.staffId, resultado)
                }
                is RespuestaDelServidor.Entro -> {
                    fuente.alEntrarOtraPersona()
                    // Quien entró se lee DESPUÉS del relevo, y su PIN se guarda antes de destapar (al destaparse, la pantalla se va).
                    val ahora = fuente.sesion()
                    sidVisto = ahora?.sid
                    conElDedo(sesion, dedo, pin, ahora?.staffId, ResultadoDelDestape.ENTRO_OTRA_PERSONA)
                    actividad()
                    quitar()
                    ResultadoDelDestape.ENTRO_OTRA_PERSONA
                }
                RespuestaDelServidor.Incorrecto -> if (deLaCajita == null) fallo(sesion, PIN_INCORRECTO) else {
                    // Con huella, el SERVIDOR sólo contesta esto en el corte del relevo (la titular tiene operaciones sin enviar, Codex
                    // r2 #13): el PIN sigue siendo de esa persona. Se dice el corte arriba, en su aviso (no se repite abajo), y la cajita
                    // no se toca.
                    val corte = textoDelRelevo(fuente.nombre(), pendientes)
                    _estado.update { if (corte != null) it.copy(avisoDelRelevo = corte) else it.copy(error = PIN_INCORRECTO) }
                    ResultadoDelDestape.SIGUE_TAPADA
                }
                is RespuestaDelServidor.Mensaje -> {
                    _estado.update { it.copy(error = r.texto) }
                    // Primero su texto; después, con `HUELLA_PIN_VIEJO`, se olvida ese PIN en el alcance del candado (no espera la lista).
                    dedoAPin?.alContestar(sesion.venueId, dedo, pin, null, r.code, alcance)
                    ResultadoDelDestape.SIGUE_TAPADA
                }
                // 3. Sin respuesta (o 5xx) y la caja tampoco conoce ese PIN (hz:45c542ef:D4: si lo conoce, ya entró arriba): el verificador
                // viejo de la titular SÍ abre con lo tecleado. El de la cajita, sólo si sigue siendo suyo.
                RespuestaDelServidor.SinRespuesta -> when {
                    !esDeLaTitular -> {
                        _estado.update { it.copy(error = textoDelRelevo(fuente.nombre(), pendientes) ?: NO_TE_CONOCE_SIN_INTERNET) }
                        ResultadoDelDestape.SIGUE_TAPADA
                    }
                    deLaCajita != null -> abrirConLaCajita(sesion, deLaCajita, v!!)
                    else -> conElDedo(sesion, dedo, pin, sesion.staffId, abrir(sesion))
                }
                // Ya van varios PIN que nadie conoce, aquí o en el checador: 30 s sin revisar ninguno, tampoco el de la titular.
                is RespuestaDelServidor.Espera -> {
                    fuente.guardarIntentos(IntentosDelCandado(sesion.sid, esperaHasta = pared() + r.ms))
                    val falta = esperaRestante(sesion)
                    _estado.update { it.copy(error = textoDeEspera(falta), esperaSegundos = falta) }
                    ResultadoDelDestape.SIGUE_TAPADA
                }
            }
        } finally {
            _estado.update { it.copy(enviando = false) }
        }
    }

    /**
     * El PIN de la cajita de la titular abre con el verificador de aquí (sin red, o sin respuesta del SERVIDOR) sólo si la cajita lo SIGUE
     * teniendo para esa persona y esa revisión, y si la versión del PIN no cambió (Codex windows r1 #2): mientras se esperaba, la lista
     * nueva pudo quitar su huella o la huella del SERVIDOR traer otro PIN. Si no, no abre y se dice lo que el SERVIDOR diría
     * (`HUELLA_PIN_VIEJO`), sin sumar a la espera: nadie está adivinando un PIN.
     */
    private fun abrirConLaCajita(sesion: SesionDelCandado, dedo: DelDedo.MandarPin, v: VerificadorDePin): ResultadoDelDestape {
        var abierta: ResultadoDelDestape? = null
        if (dedoAPin?.sigueGuardado(sesion.venueId, dedo) == true) {
            fuente.siLaVersionSigue(sesion.sid, v.pinVersion) { abierta = abrir(sesion) }
        }
        abierta?.let { return it }
        _estado.update { it.copy(error = DedoAPin.TEXTO_PIN_VIEJO) }
        return ResultadoDelDestape.SIGUE_TAPADA
    }

    /** Abrió (o entró otra persona) tras una «Primera vez»: el PIN se guarda en la cajita si [quien] es la persona del dedo. */
    private suspend fun conElDedo(
        sesion: SesionDelCandado,
        dedo: DelDedo?,
        pin: String,
        quien: String?,
        resultado: ResultadoDelDestape,
    ): ResultadoDelDestape {
        if (resultado != ResultadoDelDestape.SIGUE_TAPADA && quien != null) {
            dedoAPin?.alContestar(sesion.venueId, dedo, pin, QuienEntro.Staff(quien), null, alcance)
        }
        return resultado
    }

    /** La franja: aprende el PIN de quien tiene la sesión. null = quedó armado; si no, lo que se dice. */
    suspend fun aprender(pin: String): String? {
        val sesion = fuente.sesion() ?: return textoDeLaFranja(Armado.SIN_SESION)
        if (pin.length !in 4..10) return "El PIN es de 4 a 10 dígitos."
        val sello = fuente.sello()
        return when (val r = fuente.aprender(pin)) {
            is RespuestaDelServidor.Abierto -> {
                val version = r.pinVersion ?: return "No se pudo activar el bloqueo. Inténtalo de nuevo."
                val v = withContext(pesado) { VerificadorDePin.crear(pin, sesion, version) }
                if (fuente.guardarVerificador(sello, v)) null else "Ya entró otra persona en este aparato."
            }
            RespuestaDelServidor.Incorrecto -> PIN_INCORRECTO
            is RespuestaDelServidor.Mensaje -> r.texto
            RespuestaDelServidor.SinRespuesta -> "Sin conexión: para activar el bloqueo se necesita internet."
            is RespuestaDelServidor.Entro, is RespuestaDelServidor.Espera -> null
        }
    }

    private fun armadoAhora(sesion: SesionDelCandado?): Armado {
        val pin = fuente.pinDeLaSesion()?.takeIf { it.sid == sesion?.sid }
        return armado(fuente.ajuste(), sesion, pin?.tienePin, estadoDelVerificador(fuente.verificador(), sesion, pin?.version))
    }

    private fun versionDe(sesion: SesionDelCandado): String? = fuente.pinDeLaSesion()?.takeIf { it.sid == sesion.sid }?.version

    /** Lo del disco primero y lo de la pantalla al final: lo último que se lee es lo más reciente (Codex bloqueo r1 #2). */
    private suspend fun senales(): SenalesDeReposo {
        val cobros = fuente.cobrosSinDesenlace()
        val maquina = fuente.maquinaCobrando()
        return SenalesDeReposo(
            enRaizDePestana = PantallaDelPos.enRaiz.value,
            ventanasAbiertas = PantallaDelPos.ventanasAbiertas.value,
            cobroAbierto = PantallaDelPos.cobroAbierto.value || PaymentOverlayState.isPaying.value,
            carritoConAbono = PantallaDelPos.carritoConAbono.value,
            cobrosSinDesenlace = cobros,
            maquinaCobrando = maquina,
        )
    }

    private suspend fun avisoDelRelevo(nombre: String) =
        textoDelRelevo(nombre, fuente.paraElRelevo().frenan + fuente.cobrosSinDesenlace())

    /**
     * Tapa sólo si la decisión ([sigue]) se vuelve a cumplir JUSTO antes (Codex bloqueo r1 #2): el aviso del relevo lee el disco y en ese
     * rato la cajera pudo volver (un toque reinicia el reloj) o la máquina de efectivo empezar a cobrar. Entre esa última lectura y tapar
     * no hay otra espera.
     */
    private suspend fun tapar(sigue: suspend () -> Boolean) {
        val aviso = avisoDelRelevo(fuente.nombre())
        val maquinaAntes = PantallaDelPos.cambiosDeLaMaquina()
        if (!sigue()) return
        // La guarda común con la máquina (Codex bloqueo r2 #2): si apartó o soltó una venta durante la revisión, no se tapa.
        if (!PantallaDelPos.taparSi(maquinaAntes)) return
        _estado.update { it.copy(tapada = true, error = null, avisoDelRelevo = aviso, nombre = fuente.nombre()) }
    }

    private fun quitar() {
        _estado.update { it.copy(tapada = false, error = null, avisoDelRelevo = null, esperaSegundos = 0) }
        PantallaDelPos.marcarTapada(false)
    }

    private fun abrir(sesion: SesionDelCandado): ResultadoDelDestape {
        fuente.guardarIntentos(IntentosDelCandado(sesion.sid))
        actividad()
        quitar()
        return ResultadoDelDestape.ABIERTA
    }

    private fun fallo(sesion: SesionDelCandado, texto: String): ResultadoDelDestape {
        val siguiente = trasUnFallo(intentosDe(sesion), pared())
        fuente.guardarIntentos(siguiente)
        val segundos = esperaRestante(sesion)
        _estado.update { it.copy(error = if (segundos > 0) textoDeEspera(segundos) else texto, esperaSegundos = segundos) }
        return ResultadoDelDestape.SIGUE_TAPADA
    }

    private fun intentosDe(sesion: SesionDelCandado) =
        fuente.intentos()?.takeIf { it.sid == sesion.sid } ?: IntentosDelCandado(sesion.sid)

    private fun esperaRestante(sesion: SesionDelCandado?): Int {
        val hasta = sesion?.let { intentosDe(it).esperaHasta } ?: return 0
        return ((hasta - pared() + 999) / 1_000).toInt().coerceAtLeast(0)
    }

    companion object {
        /** Lo más que la pantalla de arranque espera a conocer la ruta restaurada (sólo si la caja nunca se compone). */
        const val TOPE_DEL_ARRANQUE_MS = 15_000L
    }
}
