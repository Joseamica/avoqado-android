package com.avoqado.pos.dactilar

import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** Quién acaba de entrar con su PIN, según lo que contestó el SERVIDOR (o [NoSe] si no lo dijo). */
sealed interface QuienEntro {
    data class Staff(val staffId: String) : QuienEntro
    data class StaffVenue(val staffVenueId: String) : QuienEntro
    data object NoSe : QuienEntro
}

/**
 * La cajita de PINs de ESTA caja (hz:45c542ef:D1): el PIN de quien ya confirmó su dedo aquí, para que la próxima vez el dedo lo
 * escriba por él. Sólo se llena en la «Primera vez» (el SERVIDOR dijo que el PIN es de esa persona), por la revisión de su
 * huella: si ella vuelve a registrar el dedo o su PIN cambia, la revisión ya no coincide y se pide el PIN otra vez.
 *
 * Nunca lanza hacia los teclados: lo que no se puede leer o guardar es una cajita vacía, y el PIN se vuelve a pedir. Cada escritura
 * lleva la época con que empezó (ver [AlmacenDactilar]); el PIN jamás va a un log.
 */
@Singleton
class CajitaDePines @Inject constructor(private val almacen: AlmacenDactilar) {
    private val candado = Any()   // leer-cambiar-escribir de un mismo mapa, de uno en uno

    /** La época del aparato ahora: se toma al poner el dedo y se pasa a [guardarSiEsSuyo]. */
    fun epoca(): Long = almacen.epoca()

    /** El PIN guardado de esa persona, sólo si lo guardó para esta [revision] de su huella. */
    fun pinDe(venueId: String, staffVenueId: String, revision: String): String? = seguro(null) {
        leerMapa(venueId)[staffVenueId]?.takeIf { it.revision == revision }?.pin?.takeIf { it.isNotEmpty() }
    }

    /** El SERVIDOR rechazó por viejo el PIN que esta caja tenía de esa persona para esta [revision]: su PIN cambió ([quitar]). */
    fun pinCambio(venueId: String, staffVenueId: String, revision: String): Boolean = seguro(false) {
        leerMapa(venueId)[staffVenueId]?.let { it.revision == revision && it.pin.isEmpty() } == true
    }

    /** Guarda [pin] sólo si quien entró ES la persona de [huella]. [epoca] es la del aparato cuando empezó el intento. */
    fun guardarSiEsSuyo(venueId: String, huella: HuellaDeLaSucursal, pin: String, quienEntro: QuienEntro, epoca: Long) = seguro(Unit) {
        val esSuyo = when (quienEntro) {
            is QuienEntro.Staff -> quienEntro.staffId == huella.staffId
            is QuienEntro.StaffVenue -> quienEntro.staffVenueId == huella.staffVenueId
            QuienEntro.NoSe -> false
        }
        if (!esSuyo || pin.isEmpty()) return@seguro
        synchronized(candado) {
            val mapa = leerMapa(venueId)
            mapa[huella.staffVenueId] = PinGuardado(huella.revision, pin)
            escribir(epoca, venueId, mapa)
        }
    }

    /**
     * Quita el PIN de esa persona, pero sólo el de esa [revision]: un rechazo tardío de la huella vieja no borra el de la nueva. Deja la
     * marca sin PIN ([pinCambio]): la próxima vez su dedo dice «Tu PIN cambió» y no «Primera vez» (sesión del dedo, 9-dic). La marca se
     * va con [podar] (otra revisión o ya sin huella) o al guardar el PIN nuevo.
     */
    fun quitar(venueId: String, staffVenueId: String, revision: String) = seguro(Unit) {
        synchronized(candado) {
            val epoca = almacen.epoca()
            val mapa = leerMapa(venueId)
            if (mapa[staffVenueId]?.revision != revision) return@seguro
            mapa[staffVenueId] = PinGuardado(revision, SIN_PIN)
            escribir(epoca, venueId, mapa)
        }
    }

    /** Se queda sólo con lo vigente: [vigentes] es staffVenueId → revisión. Lo que no esté o tenga otra revisión se borra. */
    fun podar(venueId: String, vigentes: Map<String, String>) = seguro(Unit) {
        synchronized(candado) {
            val epoca = almacen.epoca()
            val mapa = leerMapa(venueId)
            val quedan = mapa.filter { (id, guardado) -> vigentes[id] == guardado.revision }
            if (quedan.size == mapa.size) return@seguro   // nada cambió: nada se escribe
            escribir(epoca, venueId, quedan)
        }
    }

    /** Un mapa nuevo cada vez; ilegible = vacío (se vuelve a llenar sobre él). */
    private fun leerMapa(venueId: String): MutableMap<String, PinGuardado> {
        val texto = almacen.leer(LlavesDactilares.pines(venueId)) ?: return mutableMapOf()
        return try {
            json.decodeFromString<Map<String, PinGuardado>>(texto).toMutableMap()
        } catch (e: Exception) {
            Log.w(TAG, "La cajita de PINs no se pudo leer (${e.javaClass.simpleName}): se empieza vacía")
            mutableMapOf()
        }
    }

    /** Si no queda, el PIN se vuelve a pedir en la «Primera vez»; no hay nada que decirle a nadie. */
    private fun escribir(epoca: Long, venueId: String, mapa: Map<String, PinGuardado>) {
        val texto = if (mapa.isEmpty()) null else json.encodeToString(mapa)
        almacen.escribirEnEpoca(epoca, LlavesDactilares.pines(venueId), texto)
    }

    private inline fun <T> seguro(siFalla: T, bloque: () -> T): T = try {
        bloque()
    } catch (e: Exception) {
        Log.w(TAG, "La cajita de PINs falló (${e.javaClass.simpleName})")   // nunca el mensaje: podría traer un PIN
        siFalla
    }

    private companion object {
        const val TAG = "CajitaDePines"

        /** La marca de [quitar]: un PIN vacío nunca se guarda ([guardarSiEsSuyo]) ni se manda ([pinDe]). */
        const val SIN_PIN = ""
        val json = Json { ignoreUnknownKeys = true }
    }
}

@Serializable
private class PinGuardado(val revision: String, val pin: String) {
    override fun toString() = "PinGuardado(revision=$revision)"   // el PIN no sale ni por accidente
}
