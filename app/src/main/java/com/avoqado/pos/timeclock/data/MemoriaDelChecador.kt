package com.avoqado.pos.timeclock.data

import android.util.Log
import com.avoqado.pos.auth.data.model.UserData
import com.avoqado.pos.bloqueo.ESPERA_TRAS_FALLOS_MS
import com.avoqado.pos.bloqueo.FALLOS_ANTES_DE_ESPERAR
import com.avoqado.pos.bloqueo.VerificadorDePin
import com.avoqado.pos.dactilar.AlmacenDactilar
import com.avoqado.pos.dactilar.LlavesDactilares
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/** El turno abierto de una persona según lo último que supo esta caja. Se nombra por su id o por la llave de su Entrada, si se checó aquí. */
@Serializable
data class TurnoRecordado(
    /** ISO en UTC, como lo manda el SERVIDOR. */
    val clockInTime: String,
    val timeEntryId: String? = null,
    val llaveEntrada: String? = null,
    val enDescanso: Boolean = false,
    /** El id del descanso abierto; sin [enDescanso], la llave con que se pidió uno que se quedó sin respuesta. */
    val descanso: String? = null,
)

/** Una persona que ya se identificó en esta caja con internet. [firma]: con ella suben sus checadas (la emite el SERVIDOR). */
@Serializable
data class PersonaRecordada(
    val staffId: String,
    val nombre: String,
    val role: String? = null,
    val roleDisplayName: String? = null,
    val pideFoto: Boolean = false,
    val firma: String,
    val turno: TurnoRecordado? = null,
    val vistoEn: Long,
)

/**
 * Con qué entra alguien sin internet (hz:45c542ef:D4): quién es y qué puede hacer, como lo dijo el SERVIDOR la última vez, y la [credencial]
 * con que él abre su sesión cuando vuelve la red. [pinVersion]: la de su PIN cuando entró; con ella se pregunta si sigue siendo el mismo.
 */
@Serializable
data class AccesoRecordado(val quien: UserData, val pinVersion: String, val credencial: String, val vistoEn: Long)

/** Lo que dice la caja de un PIN cuando el SERVIDOR no contesta. */
sealed interface Reconocido<out T> {
    data class Es<T>(val quien: T) : Reconocido<T>
    data object NoLoConoce : Reconocido<Nothing>
    /** Tras [FALLOS_ANTES_DE_ESPERAR] PIN que nadie conoce no se revisa ninguno, tampoco el bueno: si no, la espera diría cuál es. */
    data class Espera(val ms: Long) : Reconocido<Nothing>
}

/**
 * A quién reconoce el reloj checador de ESTA caja cuando no hay internet (hz:45c542ef:D4): sólo a quien ya se identificó aquí con internet, y
 * como lo dijo el SERVIDOR aquella vez.
 *
 * El PIN no se guarda: cada persona está bajo la huella de su PIN (PBKDF2 con una sal de la sucursal, como el bloqueo de pantalla), en el
 * almacén cifrado de las huellas, que se vacía al terminar la sesión del aparato. Un PIN que pasa a otra persona pisa a la anterior, y uno
 * que el SERVIDOR rechaza se olvida. Nunca lanza: lo que no se puede leer es «no la conozco».
 *
 * También a quién deja entrar sin internet ([AccesoRecordado]): sólo a quien ya entró aquí con su PIN. Checar no da entrada, ni al revés. Los
 * PIN que nadie conoce se cuentan juntos para el checador, «Cambiar usuario» y el candado, y la cuenta sobrevive a reiniciar la app.
 */
@Singleton
class MemoriaDelChecador @Inject constructor(private val almacen: AlmacenDactilar) {
    internal var ahora: () -> Long = System::currentTimeMillis
    private val candado = Any()   // leer-cambiar-escribir, de uno en uno

    // De qué pregunta sale lo que se sabe, en [orden]: el turno de cada quien, y de quién es cada PIN (o que ya no es de nadie). Bajo [candado].
    private val preguntado = HashMap<Pair<String, String>, Long>()
    private val delPin = HashMap<String, Long>()

    // Las preguntas que nadie ha contestado, y lo que confirmaron las checadas mientras tanto: es lo que a sus respuestas les puede faltar.
    private val enCamino = HashSet<Long>()   // los tres, bajo [enCamino]
    private val confirmado = ArrayList<Confirmado>()
    private var orden = 0L
    private class Confirmado(val momento: Long, val quien: Pair<String, String>, val cambio: (TurnoRecordado?) -> TurnoRecordado?)

    /** La época del aparato ahora: se toma antes de preguntarle al SERVIDOR y se pasa a [recordar]. */
    fun epoca(): Long = almacen.epoca()

    /** El momento de una pregunta: se toma antes de hacerla, se pasa a [recordar] y al acabar se le dice a [contesto]. */
    fun momento(): Long = synchronized(enCamino) { siguiente().also { enCamino += it } }

    /** A la pregunta de [momento] ya le contestaron, o ya nadie la espera. */
    fun contesto(momento: Long): Unit = synchronized(enCamino) {
        enCamino -= momento
        confirmado.removeAll { c -> enCamino.none { it < c.momento } }
    }

    /** El número de una pregunta de la que sólo importa si rechaza el PIN («Cambiar usuario»). Se toma antes de hacerla y se pasa a [olvidar]. */
    fun siguiente(): Long = synchronized(enCamino) { ++orden }

    /**
     * Lo que contestó el SERVIDOR a lo que se le preguntó en [preguntadoEn], más lo que confirmaron sus checadas desde entonces: no se sabe si él
     * ya las contaba, y contarlas dos veces no cambia nada (hz:5930cb52:D2). [yaTermino]: la llave de la Entrada que él dice que ya tiene salida.
     * Si a una pregunta más nueva ya le contestaron, manda ésa. Devuelve el turno que vale.
     */
    fun recordar(
        venueId: String, pin: String, persona: PersonaRecordada, epoca: Long, preguntadoEn: Long = siguiente(), yaTermino: String? = null,
    ): TurnoRecordado? = seguro(persona.turno) {
        synchronized(candado) {
            val r = leer(venueId)
            val quien = venueId to persona.staffId
            val antes = r.personas.values.firstOrNull { it.staffId == persona.staffId }
            if (antes != null && (preguntado[quien] ?: 0) > preguntadoEn) return@seguro antes.turno
            val turno = synchronized(enCamino) { confirmado.filter { it.momento > preguntadoEn && it.quien == quien } }.fold(persona.turno) { t, c -> c.cambio(t) }
                ?.takeUnless { yaTermino != null && it.llaveEntrada == yaTermino }
            val llave = r.llaveDe(pin)
            if ((delPin[llave] ?: 0) > preguntadoEn) return@seguro turno   // ese PIN ya es de otra persona, o de nadie
            preguntado[quien] = preguntadoEn
            delPin[llave] = preguntadoEn
            val otras = r.personas.filterValues { it.staffId != persona.staffId && vigente(it.vistoEn) }
            escribir(epoca, venueId, r.copy(personas = otras + (llave to persona.copy(turno = turno))))
            turno
        }
    }

    /** Lo que recuerda de [staffId], sin su PIN; null si no la conoce. */
    fun de(venueId: String, staffId: String): PersonaRecordada? = seguro(null) {
        synchronized(candado) { leer(venueId).personas.values.firstOrNull { it.staffId == staffId } }
    }

    /** De quién es ese PIN para checar. */
    fun buscar(venueId: String, pin: String): Reconocido<PersonaRecordada> =
        reconocer(venueId, pin) { llave -> personas[llave]?.takeIf { vigente(it.vistoEn) } }

    /** De quién es ese PIN para entrar a la caja. */
    fun acceso(venueId: String, pin: String): Reconocido<AccesoRecordado> =
        reconocer(venueId, pin) { llave -> accesos[llave]?.takeIf { vigente(it.vistoEn) } }

    private inline fun <T> reconocer(venueId: String, pin: String, deQuien: Recuerdos.(String) -> T?): Reconocido<T> = seguro(Reconocido.NoLoConoce) {
        synchronized(candado) {
            val epoca = almacen.epoca()
            val r = leer(venueId)
            if (r.vacia()) return@seguro Reconocido.NoLoConoce
            val hoy = ahora()
            if (r.desconocidos.size >= FALLOS_ANTES_DE_ESPERAR) {
                (r.desconocidos.last() + ESPERA_TRAS_FALLOS_MS - hoy).takeIf { it in 1..ESPERA_TRAS_FALLOS_MS }?.let { return@seguro Reconocido.Espera(it) }
            }
            val llave = r.llaveDe(pin)
            r.deQuien(llave)?.let { return@seguro Reconocido.Es(it) }
            // El de alguien que la caja sí conoce (sólo checa aquí, o hace mucho que no viene) no es alguien adivinando.
            if (llave !in r.personas && llave !in r.accesos) {
                val antes = if (r.desconocidos.size >= FALLOS_ANTES_DE_ESPERAR) emptyList() else r.desconocidos.filter { hoy - it in 0..SE_OLVIDA_EL_FALLO_MS }
                escribir(epoca, venueId, r.copy(desconocidos = antes + hoy))
            }
            Reconocido.NoLoConoce
        }
    }

    /** El SERVIDOR rechazó ese PIN en la pregunta de [preguntadoEn]. Si alguien se identificó con él en una más nueva, ya es suyo. */
    fun olvidar(venueId: String, pin: String, preguntadoEn: Long) = seguro(Unit) {
        synchronized(candado) {
            val epoca = almacen.epoca()
            val r = leer(venueId)
            val llave = r.llaveDe(pin)
            val masNueva = delPin[llave] ?: 0
            val suDuena = r.personas[llave]?.staffId?.takeIf { masNueva > preguntadoEn }
            delPin[llave] = maxOf(masNueva, preguntadoEn)
            val personas = if (suDuena == null) r.personas - llave else r.personas
            val accesos = if (suDuena == null || r.accesos[llave]?.quien?.id != suDuena) r.accesos - llave else r.accesos
            // Vacía también se escribe: con otra sal ese PIN tendría otra llave, y una respuesta anterior lo reviviría.
            if (r.vacia() || personas != r.personas || accesos != r.accesos) escribir(epoca, venueId, r.copy(personas = personas, accesos = accesos))
        }
    }

    // MARK: - Entrar sin internet

    /** Alguien acaba de entrar, o de destapar la caja, con su PIN y el SERVIDOR dijo que sí. `false` = no se pudo guardar. */
    fun recordarAcceso(venueId: String, pin: String, quien: UserData, pinVersion: String, credencial: String, epoca: Long): Boolean = seguro(false) {
        synchronized(candado) {
            val r = leer(venueId)
            val otros = r.accesos.filterValues { it.quien.id != quien.id && vigente(it.vistoEn) }
            guardar(epoca, venueId, r.copy(accesos = otros + (r.llaveDe(pin) to AccesoRecordado(quien, pinVersion, credencial, ahora()))))
        }
    }

    /** Quienes pueden entrar aquí sin internet. */
    fun accesos(venueId: String): List<AccesoRecordado> = seguro(emptyList()) { leer(venueId).accesos.values.filter { vigente(it.vistoEn) } }

    /**
     * El SERVIDOR dijo cuáles de los [preguntados] siguen entrando con ese PIN ([vigentes], por su `pinVersion`), con su puesto y sus permisos
     * de hoy: a los demás se les olvida. Sólo toca a quien se preguntó y no volvió a entrar mientras tanto con un PIN nuevo.
     */
    fun confirmarAccesos(venueId: String, preguntados: List<AccesoRecordado>, vigentes: Map<String, UserData>) = seguro(Unit) {
        synchronized(candado) {
            val epoca = almacen.epoca()
            val r = leer(venueId)
            val versiones = preguntados.associate { it.quien.id to it.pinVersion }
            val quedan = r.accesos.mapNotNull { (llave, a) ->
                if (versiones[a.quien.id] != a.pinVersion) llave to a else vigentes[a.pinVersion]?.let { llave to a.copy(quien = it) }
            }.toMap()
            if (quedan != r.accesos) escribir(epoca, venueId, r.copy(accesos = quedan))
        }
    }

    /** El SERVIDOR acaba de decir qué puede hacer hoy quien está en la pantalla: con eso vuelve a entrar sin internet, no con lo de cuando puso su PIN. */
    fun ponerPermisosAlDia(venueId: String, staffId: String, permisos: List<String>) = seguro(Unit) {
        synchronized(candado) {
            val epoca = almacen.epoca()
            val r = leer(venueId)
            val (llave, a) = r.accesos.entries.firstOrNull { it.value.quien.id == staffId } ?: return@seguro
            val venues = a.quien.venues.map { if (it.id == venueId) it.copy(permissions = permisos, permisosVigentes = true, costosOcultos = null) else it }
            if (venues != a.quien.venues) escribir(epoca, venueId, r.copy(accesos = r.accesos + (llave to a.copy(quien = a.quien.copy(venues = venues)))))
        }
    }

    // MARK: - El turno

    /** El SERVIDOR confirmó una checada de [staffId]: cambia su turno aquí, sin saber su PIN, y lo que conteste una pregunta que ya iba en camino. */
    fun cambiarTurno(venueId: String, staffId: String, cambio: (TurnoRecordado?) -> TurnoRecordado?) = seguro(Unit) {
        synchronized(candado) {
            synchronized(enCamino) { if (enCamino.isNotEmpty()) confirmado += Confirmado(siguiente(), venueId to staffId, cambio) }
            val epoca = almacen.epoca()
            val r = leer(venueId)
            val suya = r.personas.entries.firstOrNull { it.value.staffId == staffId } ?: return@seguro
            escribir(epoca, venueId, r.copy(personas = r.personas + (suya.key to suya.value.copy(turno = cambio(suya.value.turno)))))
        }
    }

    /** Su firma y su credencial valen 60 días (el SERVIDOR): recordarla más sería dejarla hacer algo que nunca va a subir. */
    private fun vigente(vistoEn: Long) = ahora() - vistoEn < VIGENCIA_MS

    private fun leer(venueId: String): Recuerdos {
        val guardado = almacen.leer(LlavesDactilares.checador(venueId))?.let { texto ->
            runCatching { json.decodeFromString<Recuerdos>(texto) }
                .onFailure { Log.w(TAG, "La memoria del checador no se pudo leer (${it.javaClass.simpleName}): se empieza vacía") }
                .getOrNull()
        }
        return guardado ?: Recuerdos(Base64.getEncoder().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes)))
    }

    private fun escribir(epoca: Long, venueId: String, r: Recuerdos) {
        guardar(epoca, venueId, r)
    }

    private fun guardar(epoca: Long, venueId: String, r: Recuerdos): Boolean =
        almacen.escribirEnEpoca(epoca, LlavesDactilares.checador(venueId), json.encodeToString(r))

    private inline fun <T> seguro(siFalla: T, bloque: () -> T): T = try {
        bloque()
    } catch (e: Exception) {
        Log.w(TAG, "La memoria del checador falló (${e.javaClass.simpleName})")   // nunca el mensaje: podría traer un PIN
        siFalla
    }

    @Serializable
    private data class Recuerdos(
        val sal: String,
        val personas: Map<String, PersonaRecordada> = emptyMap(),
        val accesos: Map<String, AccesoRecordado> = emptyMap(),
        /** Cuándo se puso cada PIN que nadie conoce. */
        val desconocidos: List<Long> = emptyList(),
    ) {
        fun vacia() = personas.isEmpty() && accesos.isEmpty()

        /** ~0.2 s en una D3: nunca en el hilo de la pantalla. */
        fun llaveDe(pin: String): String = Base64.getEncoder()
            .encodeToString(VerificadorDePin.pbkdf2(pin, Base64.getDecoder().decode(sal), VerificadorDePin.VUELTAS))
    }

    private companion object {
        const val TAG = "MemoriaDelChecador"
        const val VIGENCIA_MS = 60L * 24 * 3_600_000
        /** Un dedazo de hace rato no le cobra la espera a quien se equivoca hoy. */
        const val SE_OLVIDA_EL_FALLO_MS = 10L * 60_000
        val json = Json { ignoreUnknownKeys = true }
    }
}
