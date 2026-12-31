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
import java.util.concurrent.atomic.AtomicLong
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
    /** El descanso abierto: la llave con que se inició, o su id si empezó sin ella. */
    val descanso: String? = null,
    /** Cuándo lo dará el SERVIDOR por olvidado, en ms del reloj de la caja ([enElRelojDeLaCaja]); [SIN_LIMITE] si el negocio apagó esa regla. null: él todavía no lo conoce. */
    val vigenteHasta: Long? = null,
)

internal const val SIN_LIMITE = Long.MAX_VALUE

/** Él dice el corte con SU reloj y la caja lo mira con el de ella, que puede ir corrido: se guarda lo que falta para que llegue (Codex r9 #2). */
internal fun TurnoRecordado.enElRelojDeLaCaja(leidoEn: Long, ahora: Long) =
    if (vigenteHasta == null || vigenteHasta == SIN_LIMITE) this else copy(vigenteHasta = ahora + vigenteHasta - leidoEn / 1_000)

/**
 * Cómo quedó una persona según el SERVIDOR, que cuenta lo de todos los aparatos. La caja lo copia, no lo deduce de sus toques (hz:47a60776:D7).
 * [leidoEn]: cuándo lo leyó, con el reloj de su base: de dos respuestas vale la mayor, lleguen en el orden que lleguen. [hasta]: el último toque de
 * esta caja ([ChecadaPendienteEntity.orden]) que ya contaba. [salidas]: las de esos toques que no ha aceptado, por su llave, con su hora.
 */
data class ComoQuedo(val turno: TurnoRecordado?, val leidoEn: Long, val hasta: Long = 0, val salidas: Map<String, Long> = emptyMap())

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
    /** El último toque de esta caja que [turno] ya cuenta ([ComoQuedo.hasta]). Va junto con él: así, si la app muere, ninguno se cuenta dos veces. */
    val hasta: Long = 0,
    /** Sus Salidas de esta caja que el SERVIDOR no ha aceptado ([ComoQuedo.salidas]). También van junto con él. */
    val salidas: Map<String, Long> = emptyMap(),
) {
    internal fun quedo(v: ComoQuedo) = copy(turno = v.turno, hasta = v.hasta, salidas = v.salidas)
}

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

    // De qué pregunta sale lo que se sabe, en [orden]: los datos de cada quien, y de quién es cada PIN (o que ya no es de nadie). Bajo [candado].
    private val preguntado = HashMap<Pair<String, String>, Long>()
    private val delPin = HashMap<String, Long>()
    private val orden = AtomicLong()

    /** Lo más nuevo que dijo el SERVIDOR de cada quien, la conozca o no la caja. Bajo [candado]; lo que iba en camino no sobrevive al proceso. */
    private val masNuevo = HashMap<Pair<String, String>, ComoQuedo>()

    /** La época del aparato ahora: se toma antes de preguntarle al SERVIDOR y se pasa a [recordar]. */
    fun epoca(): Long = almacen.epoca()

    /** El momento de una pregunta: se toma antes de hacerla y se pasa a [recordar] o a [olvidar]. */
    fun momento(): Long = orden.incrementAndGet()

    /**
     * Lo que contestó el SERVIDOR a lo que se le preguntó en [preguntadoEn]. Quién es y con qué PIN, de la pregunta más nueva; su turno, de lo que
     * él leyó después ([leidoEn]; null: un SERVIDOR que no lo dice, y vale lo que contestó). [completo]: ya contaba todo lo que ella tocó aquí; si
     * no, su turno se queda como lo sabía la caja. Devuelve lo que vale.
     */
    fun recordar(
        venueId: String, pin: String, persona: PersonaRecordada, epoca: Long, preguntadoEn: Long = momento(), leidoEn: Long? = null,
        completo: Boolean = true,
    ): PersonaRecordada = seguro(persona) {
        synchronized(candado) {
            val r = leer(venueId)
            val quien = venueId to persona.staffId
            val llave = r.llaveDe(pin)
            val suya = r.personas.entries.firstOrNull { it.value.staffId == persona.staffId }
            val sabia = suya?.value?.run { ComoQuedo(turno, 0, hasta, salidas) } ?: masNuevo[quien]
            val dicho = ComoQuedo(persona.turno, leidoEn ?: 0, sabia?.hasta ?: 0, sabia?.salidas.orEmpty())
            // Se anota aunque no lo cuente todo: si después llega lo que contestó antes a esos toques, ésta ya los contaba (Codex r9 #3).
            val masNueva = if (leidoEn == null) dicho else elMasNuevo(quien, dicho)
            val vale = if (!completo && sabia != null) sabia else masNueva
            // A una pregunta más nueva ya le contestaron, o ese PIN ya es de otra persona o de nadie: de ésta sólo sirve su turno.
            if ((suya != null && (preguntado[quien] ?: 0) > preguntadoEn) || (delPin[llave] ?: 0) > preguntadoEn) {
                if (suya != null && leidoEn != null) {
                    escribir(epoca, venueId, r.copy(personas = r.personas + (suya.key to suya.value.quedo(vale))))
                }
                return@seguro persona.quedo(vale)
            }
            preguntado[quien] = preguntadoEn
            delPin[llave] = preguntadoEn
            val otras = r.personas.filterValues { it.staffId != persona.staffId && vigente(it.vistoEn) }
            persona.quedo(vale).also { escribir(epoca, venueId, r.copy(personas = otras + (llave to it))) }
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

    private fun elMasNuevo(quien: Pair<String, String>, nuevo: ComoQuedo): ComoQuedo {
        val antes = masNuevo[quien] ?: de(quien.first, quien.second)?.run { ComoQuedo(turno, 0, hasta, salidas) }
        val gana = if (antes != null && antes.leidoEn > nuevo.leidoEn) antes else nuevo
        // Lo leyó después de guardar lo de la otra respuesta: también lo cuenta.
        return ComoQuedo(gana.turno, gana.leidoEn, maxOf(antes?.hasta ?: 0, nuevo.hasta), nuevo.salidas).also { masNuevo[quien] = it }
    }

    /** El último toque de [staffId] en esta caja al que el SERVIDOR ya contestó, y con el que ya se sabe cómo quedó. */
    fun hasta(venueId: String, staffId: String): Long = synchronized(candado) { maxOf(de(venueId, staffId)?.hasta ?: 0, masNuevo[venueId to staffId]?.hasta ?: 0) }

    /** Las de [ComoQuedo.salidas]. */
    fun salidas(venueId: String, staffId: String): Map<String, Long> =
        synchronized(candado) { de(venueId, staffId)?.salidas ?: masNuevo[venueId to staffId]?.salidas.orEmpty() }

    /** El SERVIDOR contestó a lo que se tocó aquí cómo quedó [staffId]: se copia, sin saber su PIN, si no se sabe algo más nuevo. */
    fun quedo(venueId: String, staffId: String, como: ComoQuedo) = synchronized(candado) {
        val vale = elMasNuevo(venueId to staffId, como)   // aunque la caja no la conozca: una respuesta a su PIN puede venir en camino
        cambiar(venueId, staffId) { it.quedo(vale) }
    }

    /** Cambia lo que se recuerda de [staffId] sin saber su PIN. */
    fun cambiarTurno(venueId: String, staffId: String, cambio: (TurnoRecordado?) -> TurnoRecordado?) =
        cambiar(venueId, staffId) { it.copy(turno = cambio(it.turno)) }

    private fun cambiar(venueId: String, staffId: String, cambio: (PersonaRecordada) -> PersonaRecordada) = seguro(Unit) {
        synchronized(candado) {
            val epoca = almacen.epoca()
            val r = leer(venueId)
            val suya = r.personas.entries.firstOrNull { it.value.staffId == staffId } ?: return@seguro
            escribir(epoca, venueId, r.copy(personas = r.personas + (suya.key to cambio(suya.value))))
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
