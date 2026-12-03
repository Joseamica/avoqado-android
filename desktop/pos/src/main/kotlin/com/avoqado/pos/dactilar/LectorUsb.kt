package com.avoqado.pos.dactilar

import android.util.Log
import com.avoqado.lector4500.Lector4500
import com.avoqado.lector4500.SinControlador
import com.avoqado.lector4500.Transporte
import com.avoqado.lector4500.TransporteUsb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * El U.are.U 4500 de la PC (hz:45c542ef:D1). Cada [cadaMs] revisa si está: si no lo tiene abierto lo abre y lo enciende; si
 * ya lo tiene, le lee un registro para saber que sigue conectado. Nunca lanza hacia la caja: cualquier falla es
 * [EstadoDelLector.SinLector] (o [EstadoDelLector.SinControlador]) y el PIN sigue como siempre. En la Mac no hay libusb para
 * ella y se queda en SinLector.
 */
class LectorUsb(
    private val abrir: () -> Transporte = TransporteUsb::abrir,
    reloj: CoroutineScope,
    cadaMs: Long = 2_000,
) : LectorDeHuellas {
    private val _estado = MutableStateFlow<EstadoDelLector>(EstadoDelLector.SinLector)
    override val estado: StateFlow<EstadoDelLector> = _estado.asStateFlow()

    /** El USB, de uno en uno: la revisión nunca se cruza con una captura. [abierto] sólo se toca con él tomado. */
    private val usb = Mutex()
    private var abierto: Pair<Transporte, Lector4500>? = null

    init {
        reloj.launch(Dispatchers.IO) {
            while (isActive) {
                if (usb.tryLock()) try { revisar() } finally { usb.unlock() }   // capturando: la captura misma ve si se fue
                delay(cadaMs)
            }
        }
    }

    /** En tramos de 1 s para poder cancelarse; si el USB falla a media captura pasa a SinLector y devuelve null. */
    override suspend fun capturar(timeoutMs: Long): ImagenDeHuella? = usb.withLock {
        withContext(Dispatchers.IO) {
            val lector = abierto?.second ?: return@withContext null
            val limite = System.nanoTime() + timeoutMs * 1_000_000
            try {
                while (System.nanoTime() < limite) {
                    ensureActive()
                    val pixeles = try { lector.capturar(1) } catch (e: Lector4500.TiempoAgotado) { continue }
                    ensureActive() // el teclado ya cerró: esta toma se descarta
                    return@withContext ImagenDeHuella(pixeles, Lector4500.ANCHO, Lector4500.ALTO)
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                soltar(e)
                null
            }
        }
    }

    private fun revisar() {
        abierto?.let { (transporte, _) ->
            try { transporte.leerRegistros(REGISTRO_DE_ESTADO, 1) } catch (e: Exception) { soltar(e) }
            return
        }
        // Throwable y no Exception: sin la libusb de Windows, usb4java truena con errores de la JVM (UnsatisfiedLinkError…).
        val transporte = try {
            abrir()
        } catch (e: SinControlador) {
            return poner(EstadoDelLector.SinControlador, null)
        } catch (e: Throwable) {
            return poner(EstadoDelLector.SinLector, e)
        }
        abierto = transporte to Lector4500(transporte)
        try {
            abierto?.second?.arrancar()
            poner(EstadoDelLector.Listo, null)
        } catch (e: Exception) {
            soltar(e)
        }
    }

    private fun soltar(causa: Throwable) {
        abierto?.let { (transporte, lector) ->
            lector.apagar()
            runCatching { transporte.close() }
        }
        abierto = null
        poner(EstadoDelLector.SinLector, causa)
    }

    /** Sólo se anota el cambio, con la clase de la causa: nada de lo que venga del lector va al log. */
    private fun poner(nuevo: EstadoDelLector, causa: Throwable?) {
        if (_estado.value != nuevo) Log.i(TAG, "Lector de huellas: $nuevo${causa?.let { " (${it.javaClass.simpleName})" }.orEmpty()}")
        _estado.value = nuevo
    }

    private companion object {
        const val TAG = "Dactilar"
        /** HWSTAT del 4500 (el primero que lee libfprint al encender): leerlo no cambia nada y falla si ya no está. */
        const val REGISTRO_DE_ESTADO = 0x07
    }
}
