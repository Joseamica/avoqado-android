package com.avoqado.pos.dactilar

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Las llaves del almacén del aparato: nadie las escribe a mano (hz:45c542ef:D1). */
object LlavesDactilares {
    const val EPOCA = "epoca"

    /** El lector que eligió el gerente: configuración de la computadora, no de la sesión. [AlmacenDactilar.vaciar] la conserva. */
    const val LECTOR_RUTA = "lector:ruta"

    fun lista(venueId: String) = "lista:$venueId"
    fun pines(venueId: String) = "pines:$venueId"

    /** A quién reconoce el reloj checador de esta caja sin internet (hz:45c542ef:D4; `MemoriaDelChecador`). */
    fun checador(venueId: String) = "checador:$venueId"

    /**
     * El secreto con que el SERVIDOR reconoce a ESTA caja en esa sucursal. [AlmacenDactilar.vaciar] lo conserva (la activación vive
     * en el SERVIDOR); sólo lo escribe y lo borra `DactilarRepository` (al activar y con un `HUELLA_APARATO` de esa sucursal).
     */
    fun caja(venueId: String) = "caja:$venueId"

    /** Lo que [AlmacenDactilar.vaciar] no borra: el lector y el secreto de cada sucursal. */
    fun seConserva(llave: String) = llave == LECTOR_RUTA || llave.startsWith("caja:")

    /** La lista, la cajita o la memoria del checador de una sucursal que no es [venueId] (nunca el lector ni un secreto). */
    fun esDeOtraSucursal(llave: String, venueId: String) =
        (llave.startsWith("lista:") || llave.startsWith("pines:") || llave.startsWith("checador:")) &&
            llave != lista(venueId) && llave != pines(venueId) && llave != checador(venueId)
}

/**
 * Lo que esta caja guarda de las huellas (la lista de la sucursal, la cajita de PINs, el secreto de la caja y su lector) y a quién reconoce
 * su reloj checador sin internet. Es del
 * APARATO, no de quien entró: `saveLogin`, cambiar de usuario y el candado no lo tocan. La lista y la cajita sólo se vacían al terminar
 * la sesión del aparato, al cambiar de sucursal o con un rechazo definitivo del SERVIDOR; el lector y el secreto de cada sucursal
 * sobreviven a eso ([LlavesDactilares.seConserva]).
 *
 * 🔴 La [epoca] sube SÓLO en [vaciar]. Toda escritura que empezó en una época y termina en otra (una descarga lenta, un PIN que se
 * confirma justo al cerrar la sesión) no escribe: [escribirEnEpoca]. Nunca se usa la generación de la sesión: `saveLogin` la sube
 * en cada relevo y descartaría el PIN de la «Primera vez» en Cambiar usuario.
 */
interface AlmacenDactilar {
    fun leer(llave: String): String?

    /** [valor] null borra la llave. false si no quedó en el disco; nunca lanza. */
    fun escribir(llave: String, valor: String?): Boolean

    fun epoca(): Long

    /** Borra las listas y las cajitas (todo menos lo que [LlavesDactilares.seConserva]: el lector y cada secreto) y sube la época. */
    fun vaciar()

    /** [escribir] sólo si [epocaEsperada] sigue siendo la del almacén. La versión real lo hace sin que un [vaciar] se meta entre las dos cosas. */
    fun escribirEnEpoca(epocaEsperada: Long, llave: String, valor: String?): Boolean =
        epocaEsperada == epoca() && escribir(llave, valor)

    /**
     * false si no se puede confiar en lo que devuelve: el archivo no se pudo abrir, o un [vaciar] no llegó al disco (lo viejo sigue
     * ahí y no se lee). Quien enseña la lista lo dice («No pude guardar las huellas en esta computadora»), no la da por buena.
     */
    val disponible: Boolean get() = true

    /** Si un [vaciar] no llegó al disco, lo intenta otra vez ahora (el sondeo y «Activar», antes de rendirse; Codex windows r2 #4). */
    fun terminarElVaciado() {}

    /**
     * Borra la lista y la cajita de toda sucursal que no es [venueId] ([LlavesDactilares.esDeOtraSucursal]), sólo si [epocaEsperada]
     * sigue siendo la del almacén. Al arrancar con sesión (Codex windows r2 #6): un apagón entre guardar la sesión de otra sucursal y
     * vaciar dejaba las huellas de la anterior.
     */
    fun soltarOtrasSucursales(venueId: String, epocaEsperada: Long) {}
}

/**
 * El almacén real: EncryptedSharedPreferences en su PROPIO archivo `avoqado_dactilar` (en WINDOWS es DPAPI del usuario), siempre con
 * `commit()`. Nunca lanza: lo que no se puede abrir, leer o escribir se dice con null o false.
 *
 * - Con `commit()` en false Android ya cambió su copia en memoria y WINDOWS la restaura: quien escribe no vuelve a leer para saber
 *   si quedó.
 * - Un archivo que no se pudo abrir NO se da por perdido hasta reiniciar: se vuelve a intentar en el siguiente acceso, con una
 *   pausa corta ([PAUSA_TRAS_FALLAR_AL_ABRIR_MS]), porque en WINDOWS un antivirus que sostiene el archivo es cosa de unos segundos.
 * - Un [vaciar] que no llegó al disco deja la época arriba, hace que [leer] no devuelva nada de lo viejo (menos lo que se conserva)
 *   y se reintenta en la siguiente escritura, antes de ella ([disponible] dice false mientras tanto).
 */
class AlmacenDactilarCifrado internal constructor(
    private val ahora: () -> Long = System::currentTimeMillis,
    private val abrir: () -> SharedPreferences,
) : AlmacenDactilar {
    private val candado = Any()

    @Volatile
    private var prefsAbiertas: SharedPreferences? = null
    private var falloAlAbrirA: Long? = null

    /** La época en esta corrida; se junta con la del disco (el mayor) en cuanto el archivo se puede leer. */
    @Volatile
    private var epocaActual = 0L

    @Volatile
    private var epocaCargada = false

    @Volatile
    private var vaciadoSinConfirmar = false

    override val disponible: Boolean get() = !vaciadoSinConfirmar && prefs() != null

    override fun leer(llave: String): String? {
        if (vaciadoSinConfirmar && !LlavesDactilares.seConserva(llave)) return null   // lo viejo sigue en el disco: no se lee
        return try {
            prefs()?.getString(llave, null)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo leer el almacén de huellas (${e.javaClass.simpleName})")
            null
        }
    }

    override fun escribir(llave: String, valor: String?): Boolean =
        synchronized(candado) { listoParaEscribir() && escribirConCandado(llave, valor) }

    override fun escribirEnEpoca(epocaEsperada: Long, llave: String, valor: String?): Boolean =
        synchronized(candado) { epocaEsperada == epoca() && listoParaEscribir() && escribirConCandado(llave, valor) }

    override fun epoca(): Long {
        if (epocaCargada) return epocaActual
        return synchronized(candado) {
            cargarEpoca()
            epocaActual
        }
    }

    override fun vaciar() {
        synchronized(candado) {
            cargarEpoca()
            epocaActual += 1   // la época sube aunque el disco no conteste: lo que ya venía en camino no escribe
            vaciadoSinConfirmar = true
            vaciarEnElDisco()
        }
    }

    override fun terminarElVaciado() {
        if (vaciadoSinConfirmar) synchronized(candado) { listoParaEscribir() }
    }

    override fun soltarOtrasSucursales(venueId: String, epocaEsperada: Long) {
        synchronized(candado) {
            if (epocaEsperada != epoca() || !listoParaEscribir()) return
            val quedo = try {
                val p = prefs() ?: return
                val ajenas = p.all.keys.filter { LlavesDactilares.esDeOtraSucursal(it, venueId) }
                if (ajenas.isEmpty()) return
                val editor = p.edit()
                ajenas.forEach { editor.remove(it) }
                editor.commit()
            } catch (e: Exception) {
                false
            }
            if (!quedo) Log.e(TAG, "No se pudieron soltar las huellas de otras sucursales: se intenta al volver a arrancar")
        }
    }

    // -- con el candado tomado --

    /** El archivo, o null si no se pudo abrir (se vuelve a intentar pasada la pausa; abrirlo bien se recuerda). */
    private fun prefs(): SharedPreferences? {
        prefsAbiertas?.let { return it }
        return synchronized(candado) {
            prefsAbiertas ?: run {
                val t = ahora()
                val fallo = falloAlAbrirA
                val enPausa = fallo != null && t >= fallo && t - fallo < PAUSA_TRAS_FALLAR_AL_ABRIR_MS
                if (enPausa) return@run null
                try {
                    abrir().also {
                        prefsAbiertas = it
                        falloAlAbrirA = null
                    }
                } catch (e: Exception) {
                    falloAlAbrirA = t
                    Log.e(TAG, "No se pudo abrir el almacén de huellas (${e.javaClass.simpleName}): se vuelve a intentar")
                    null
                }
            }
        }
    }

    private fun cargarEpoca() {
        if (epocaCargada) return
        val p = prefs() ?: return
        val deDisco = try {
            p.getLong(LlavesDactilares.EPOCA, 0L)
        } catch (e: Exception) {
            return
        }
        epocaActual = maxOf(epocaActual, deDisco)
        epocaCargada = true
    }

    /** Si un vaciado quedó a medias, se termina ANTES de escribir; si todavía no puede, no se escribe encima de lo viejo. */
    private fun listoParaEscribir(): Boolean = !vaciadoSinConfirmar || vaciarEnElDisco()

    /** Borra todo menos lo que se conserva y deja la época, en UN solo commit. Con el candado tomado. */
    private fun vaciarEnElDisco(): Boolean {
        val p = prefs()
        val quedo = p != null && try {
            cargarEpoca()
            val conservar = p.all.filterKeys(LlavesDactilares::seConserva)
            val editor = p.edit().clear().putLong(LlavesDactilares.EPOCA, epocaActual)   // clear() va antes que los put
            conservar.forEach { (llave, valor) -> if (valor is String) editor.putString(llave, valor) }
            editor.commit()
        } catch (e: Exception) {
            false
        }
        vaciadoSinConfirmar = !quedo
        if (!quedo) Log.e(TAG, "No se pudo vaciar el almacén de huellas en el disco: no se lee lo viejo y se reintenta al escribir")
        return quedo
    }

    private fun escribirConCandado(llave: String, valor: String?): Boolean {
        val quedo = try {
            val editor = prefs()?.edit()
            when {
                editor == null -> false
                valor == null -> editor.remove(llave).commit()
                else -> editor.putString(llave, valor).commit()
            }
        } catch (e: Exception) {
            false
        }
        if (!quedo) Log.e(TAG, "No se pudo guardar en el almacén de huellas")   // nunca la llave ni el valor
        return quedo
    }

    companion object {
        /** Su propio archivo: nunca `avoqado_secure_prefs`, que es de la sesión. */
        const val ARCHIVO = "avoqado_dactilar"

        /** Tras no poder abrir el archivo, no se vuelve a intentar antes de esto (cada acceso de un teclado lo intentaría). */
        internal const val PAUSA_TRAS_FALLAR_AL_ABRIR_MS = 2_000L

        private const val TAG = "AlmacenDactilar"

        fun deContexto(context: Context): AlmacenDactilarCifrado = deContexto(context, ::abrirCifradas)

        internal fun deContexto(context: Context, crear: (Context, String) -> SharedPreferences) =
            AlmacenDactilarCifrado { crear(context, ARCHIVO) }

        private fun abrirCifradas(context: Context, nombre: String): SharedPreferences = EncryptedSharedPreferences.create(
            context,
            nombre,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }
}
