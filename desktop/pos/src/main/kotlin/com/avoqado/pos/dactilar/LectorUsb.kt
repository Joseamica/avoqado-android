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
 *
 * Con más de un lector en la PC abre el que el gerente eligió ([LlavesDactilares.LECTOR_RUTA] en el [almacen]); sin elección y con
 * varios, SinLector (quien lo ve distingue «hay varios» con `lectores().size > 1`). La ruta guardada se lee en cada revisión: si
 * cambia con la caja abierta se suelta el lector y se abre el nuevo, nunca a media captura (la captura tiene el [usb]). Si sin ruta
 * guardada conectan un segundo, se suelta el abierto: SinLector, como al arrancar con dos.
 */
class LectorUsb(
    private val abrir: (String?) -> Transporte = TransporteUsb::abrir,
    private val lectores: () -> List<String> = TransporteUsb::lectores,
    private val almacen: AlmacenDactilar,
    reloj: CoroutineScope,
    cadaMs: Long = 2_000,
) : LectorDeHuellas {
    private val _estado = MutableStateFlow<EstadoDelLector>(EstadoDelLector.SinLector)
    override val estado: StateFlow<EstadoDelLector> = _estado.asStateFlow()

    /** El USB, de uno en uno: la revisión nunca se cruza con una captura. [abierto] sólo se toca con él tomado. */
    private val usb = Mutex()
    private var abierto: Pair<Transporte, Lector4500>? = null

    /** La ruta guardada con la que se abrió [abierto] (null = «el único»). */
    private var rutaAbierta: String? = null

    /** Las rutas de los lectores conectados, para ofrecerlas en «Elige el lector». Nunca lanza: sin libusb, ninguno. */
    override fun lectores(): List<String> = try { lectores.invoke() } catch (e: Throwable) { emptyList() }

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
        val pedida = almacen.leer(LlavesDactilares.LECTOR_RUTA)?.takeIf { it.isNotBlank() }
        abierto?.let { (transporte, _) ->
            if (pedida == rutaAbierta) {
                // Conectaron otro y nadie ha elegido (Codex windows r1 #10): como al arrancar con dos, se suelta y «Elige el lector».
                if (pedida == null && lectores().size > 1) {
                    cerrar()
                    return poner(EstadoDelLector.SinLector, null)
                }
                try { transporte.leerRegistros(REGISTRO_DE_ESTADO, 1) } catch (e: Exception) { soltar(e) }
                return
            }
            cerrar()   // eligieron otro: se suelta éste y se abre el nuevo en esta misma revisión, sin pasar por SinLector
        }
        // Throwable y no Exception: sin la libusb de Windows, usb4java truena con errores de la JVM (UnsatisfiedLinkError…).
        val transporte = try {
            abrir(pedida)
        } catch (e: SinControlador) {
            return poner(EstadoDelLector.SinControlador, null)
        } catch (e: Throwable) {
            return poner(EstadoDelLector.SinLector, e)
        }
        abierto = transporte to Lector4500(transporte) { Log.i(TAG, it) }   // interrupciones y tamaños, nunca la imagen
        rutaAbierta = pedida
        try {
            abierto?.second?.arrancar()
            poner(EstadoDelLector.Listo, null)
        } catch (e: Exception) {
            soltar(e)
        }
    }

    private fun cerrar() {
        abierto?.let { (transporte, lector) ->
            lector.apagar()
            runCatching { transporte.close() }
        }
        abierto = null
    }

    private fun soltar(causa: Throwable) {
        cerrar()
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
