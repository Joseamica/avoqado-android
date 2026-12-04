package com.avoqado.pos.dactilar

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Las llaves del almacén del aparato: nadie las escribe a mano (hz:45c542ef:D1). */
object LlavesDactilares {
    const val EPOCA = "epoca"
    const val LECTOR_RUTA = "lector:ruta"

    fun lista(venueId: String) = "lista:$venueId"
    fun pines(venueId: String) = "pines:$venueId"

    /** El secreto con que el SERVIDOR reconoce a ESTA caja. Vaciar el almacén lo borra. */
    fun caja(venueId: String) = "caja:$venueId"
}

/**
 * Lo que esta caja guarda de las huellas (la lista de la sucursal, la cajita de PINs, el secreto de la caja y su lector). Es del
 * APARATO, no de quien entró: `saveLogin`, cambiar de usuario y el candado no lo tocan. Sólo se vacía al terminar la sesión del
 * aparato, al cambiar de sucursal o con un rechazo definitivo del SERVIDOR.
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

    /** Borra todo y sube la época. */
    fun vaciar()

    /** [escribir] sólo si [epocaEsperada] sigue siendo la del almacén. La versión real lo hace sin que un [vaciar] se meta entre las dos cosas. */
    fun escribirEnEpoca(epocaEsperada: Long, llave: String, valor: String?): Boolean =
        epocaEsperada == epoca() && escribir(llave, valor)
}

/**
 * El almacén real: EncryptedSharedPreferences en su PROPIO archivo `avoqado_dactilar` (en WINDOWS es DPAPI del usuario), siempre con
 * `commit()`. Nunca lanza: lo que no se puede abrir, leer o escribir se dice con null o false. Con `commit()` en false Android ya
 * cambió su copia en memoria: quien escribe no vuelve a leer para saber si quedó (la lista se queda vacía en memoria y avisa).
 */
class AlmacenDactilarCifrado internal constructor(private val abrir: () -> SharedPreferences) : AlmacenDactilar {
    private val candado = Any()

    private val prefs: SharedPreferences? by lazy {
        try {
            abrir()
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo abrir el almacén de huellas (${e.javaClass.simpleName})")
            null
        }
    }

    @Volatile
    private var epocaEnMemoria: Long? = null

    override fun leer(llave: String): String? = try {
        prefs?.getString(llave, null)
    } catch (e: Exception) {
        Log.w(TAG, "No se pudo leer el almacén de huellas (${e.javaClass.simpleName})")
        null
    }

    override fun escribir(llave: String, valor: String?): Boolean = synchronized(candado) { escribirConCandado(llave, valor) }

    override fun escribirEnEpoca(epocaEsperada: Long, llave: String, valor: String?): Boolean =
        synchronized(candado) { epocaEsperada == epoca() && escribirConCandado(llave, valor) }

    override fun epoca(): Long = epocaEnMemoria ?: synchronized(candado) {
        epocaEnMemoria ?: leerEpocaDelDisco().also { epocaEnMemoria = it }
    }

    private fun leerEpocaDelDisco(): Long = try {
        prefs?.getLong(LlavesDactilares.EPOCA, 0L) ?: 0L
    } catch (e: Exception) {
        0L
    }

    override fun vaciar() {
        synchronized(candado) {
            val nueva = epoca() + 1
            epocaEnMemoria = nueva   // la época sube aunque el disco no conteste: lo que ya venía en camino no escribe
            val quedo = try {
                prefs?.edit()?.clear()?.putLong(LlavesDactilares.EPOCA, nueva)?.commit() == true
            } catch (e: Exception) {
                false
            }
            if (!quedo) Log.e(TAG, "No se pudo vaciar el almacén de huellas en el disco: lo viejo sólo escribe el PIN de su dueña")
        }
    }

    private fun escribirConCandado(llave: String, valor: String?): Boolean {
        val quedo = try {
            val editor = prefs?.edit()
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
