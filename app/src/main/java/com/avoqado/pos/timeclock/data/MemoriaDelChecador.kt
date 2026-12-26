package com.avoqado.pos.timeclock.data

import android.util.Log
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

/** El turno abierto de una persona según lo último que supo esta caja. Se nombra por su id o, si su Entrada sigue en la fila, por la llave de ésta. */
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
 * A quién reconoce el reloj checador de ESTA caja cuando no hay internet (hz:45c542ef:D4): sólo a quien ya se identificó aquí con internet, y
 * como lo dijo el SERVIDOR aquella vez.
 *
 * El PIN no se guarda: cada persona está bajo la huella de su PIN (PBKDF2 con una sal de la sucursal, como el bloqueo de pantalla), en el
 * almacén cifrado de las huellas, que se vacía al terminar la sesión del aparato. Un PIN que pasa a otra persona pisa a la anterior, y uno
 * que el SERVIDOR rechaza se olvida. Nunca lanza: lo que no se puede leer es «no la conozco».
 */
@Singleton
class MemoriaDelChecador @Inject constructor(private val almacen: AlmacenDactilar) {
    internal var ahora: () -> Long = System::currentTimeMillis
    private val candado = Any()   // leer-cambiar-escribir, de uno en uno

    /** La época del aparato ahora: se toma antes de preguntarle al SERVIDOR y se pasa a [recordar]. */
    fun epoca(): Long = almacen.epoca()

    fun recordar(venueId: String, pin: String, persona: PersonaRecordada, epoca: Long) = seguro(Unit) {
        synchronized(candado) {
            val r = leer(venueId)
            val otras = r.personas.filterValues { it.staffId != persona.staffId && vigente(it) }
            escribir(epoca, venueId, r.copy(personas = otras + (r.llaveDe(pin) to persona)))
        }
    }

    fun buscar(venueId: String, pin: String): PersonaRecordada? = seguro(null) {
        val r = leer(venueId)
        if (r.personas.isEmpty()) null else r.personas[r.llaveDe(pin)]?.takeIf(::vigente)
    }

    /** El SERVIDOR rechazó ese PIN. */
    fun olvidar(venueId: String, pin: String) = seguro(Unit) {
        synchronized(candado) {
            val epoca = almacen.epoca()
            val r = leer(venueId)
            if (r.personas.isEmpty()) return@seguro
            val llave = r.llaveDe(pin)
            if (llave in r.personas) escribir(epoca, venueId, r.copy(personas = r.personas - llave))
        }
    }

    /** El SERVIDOR confirmó una checada de [staffId]: cambia su turno aquí, sin saber su PIN. */
    fun cambiarTurno(venueId: String, staffId: String, cambio: (TurnoRecordado?) -> TurnoRecordado?) = seguro(Unit) {
        synchronized(candado) {
            val epoca = almacen.epoca()
            val r = leer(venueId)
            val suya = r.personas.entries.firstOrNull { it.value.staffId == staffId } ?: return@seguro
            escribir(epoca, venueId, r.copy(personas = r.personas + (suya.key to suya.value.copy(turno = cambio(suya.value.turno)))))
        }
    }

    /** Su firma vale 60 días (el SERVIDOR): recordarla más sería dejarla checar algo que nunca va a subir. */
    private fun vigente(p: PersonaRecordada) = ahora() - p.vistoEn < VIGENCIA_MS

    private fun leer(venueId: String): Recuerdos {
        val guardado = almacen.leer(LlavesDactilares.checador(venueId))?.let { texto ->
            runCatching { json.decodeFromString<Recuerdos>(texto) }
                .onFailure { Log.w(TAG, "La memoria del checador no se pudo leer (${it.javaClass.simpleName}): se empieza vacía") }
                .getOrNull()
        }
        return guardado ?: Recuerdos(Base64.getEncoder().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes)))
    }

    private fun escribir(epoca: Long, venueId: String, r: Recuerdos) {
        almacen.escribirEnEpoca(epoca, LlavesDactilares.checador(venueId), json.encodeToString(r))
    }

    private inline fun <T> seguro(siFalla: T, bloque: () -> T): T = try {
        bloque()
    } catch (e: Exception) {
        Log.w(TAG, "La memoria del checador falló (${e.javaClass.simpleName})")   // nunca el mensaje: podría traer un PIN
        siFalla
    }

    @Serializable
    private data class Recuerdos(val sal: String, val personas: Map<String, PersonaRecordada> = emptyMap()) {
        /** ~0.2 s en una D3: nunca en el hilo de la pantalla. */
        fun llaveDe(pin: String): String = Base64.getEncoder()
            .encodeToString(VerificadorDePin.pbkdf2(pin, Base64.getDecoder().decode(sal), VerificadorDePin.VUELTAS))
    }

    private companion object {
        const val TAG = "MemoriaDelChecador"
        const val VIGENCIA_MS = 60L * 24 * 3_600_000
        val json = Json { ignoreUnknownKeys = true }
    }
}
