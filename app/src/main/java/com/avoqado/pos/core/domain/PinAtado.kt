package com.avoqado.pos.core.domain

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import kotlinx.coroutines.CancellationException

/**
 * Permisos 4e-2 (hz:1c2e2347:D7): el PIN del gerente atado a UNA operación (la [llave]) y a la persona que lo pidió.
 * Mismas reglas que el de pedidos en línea (4e-1, `OnlineOrdersViewModel.autorizar`), en una pieza que otras pantallas reusan.
 *
 * El PIN de cada llave vive sólo en memoria. Un PIN guardado de la MISMA persona se manda aunque ya tenga el permiso (el SERVIDOR no lo
 * gasta dos veces); quien lo use debe llamar [olvidar] con toda respuesta definitiva y dejarlo si se perdió la respuesta.
 */
class PinAtado(
    private val pinPrendido: () -> Boolean,
    private val pedirPin: suspend (permiso: String, llave: String, contexto: String) -> String?,
    private val persona: () -> String?,
    private val generacion: () -> Long,
    private val enLinea: () -> Boolean,
) {
    sealed interface Envio {
        /** La persona tiene el permiso: va sin token. */
        data object SinPin : Envio
        data class ConPin(val token: String) : Envio
        /** Sin red no se pide el PIN: la pantalla lo dice. */
        data object SinRed : Envio
        /** Canceló, el PIN está apagado, falló o cambió la sesión: no sale nada. */
        data object NoMandar : Envio
    }

    private data class Pin(val persona: String?, val token: String)

    /** Se usa desde un solo hilo (el principal); quien lo usa evita el doble toque. */
    private val pines = mutableMapOf<String, Pin>()

    /** Si a un gerente se le puede pedir su PIN aquí: la acción se ofrece con esto o con el permiso. */
    fun prendido(): Boolean = pinPrendido()

    /** La sesión del aparato ahora mismo: quien la ve cambiar sabe que el teclado se abrió con otra. */
    fun sello(): Long = generacion()

    fun olvidar(llave: String) {
        pines.remove(llave)
    }

    fun olvidarTodo() = pines.clear()

    suspend fun autorizar(llave: String, permiso: String, tienePermiso: Boolean, contexto: String): Envio {
        val sello = generacion()
        val quien = persona()
        // Cambió quien usa la caja: los PIN de la anterior no le sirven.
        if (pines.values.any { it.persona != quien }) olvidarTodo()
        pines[llave]?.let { return Envio.ConPin(it.token) }
        if (tienePermiso) return Envio.SinPin
        if (!pinPrendido()) return Envio.NoMandar
        if (!enLinea()) return Envio.SinRed
        val token = try {
            pedirPin(permiso, llave, contexto)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo pedir el PIN de $llave: ${e.message}")
            null
        } ?: return Envio.NoMandar
        if (generacion() != sello) {
            olvidarTodo()
            return Envio.NoMandar
        }
        pines[llave] = Pin(quien, token)
        return Envio.ConPin(token)
    }

    private companion object {
        const val TAG = "PinAtado"
    }
}

/**
 * El [PinAtado] de una pantalla: el teclado del gerente, el interruptor «PIN de gerente» del negocio, la sesión del aparato y su conexión.
 * Sin [teclado] o sin [ajustes] está apagado; sin [red] cuenta como sin conexión.
 */
fun pinAtado(
    teclado: ManagerOverrideCoordinator?,
    ajustes: TpvSettingsRepository?,
    almacen: SecureStorage,
    red: ConnectivityMonitor?,
): PinAtado = PinAtado(
    pinPrendido = { teclado != null && ajustes?.managerPinOverrideEnabled?.value == true },
    pedirPin = { permiso, llave, contexto ->
        if (teclado != null && teclado.preauthorize(permiso, llave, contexto)) teclado.tomarPreautorizado(permiso, llave) else null
    },
    persona = { almacen.userId },
    generacion = { almacen.generacion },
    enLinea = { red != null && red.isConnected.value && red.isServerReachable.value },
)
