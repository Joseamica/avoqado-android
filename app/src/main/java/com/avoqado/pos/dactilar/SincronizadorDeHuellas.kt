package com.avoqado.pos.dactilar

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tiene al día la lista de huellas de la sucursal en esta caja (hz:45c542ef:D1): la baja al arrancar la sesión y cada
 * [ParametrosDactilares.REFRESCO_MS] mientras el lector está listo, y cuando alguien la pide ([pedirAhora]). Sin red se queda con la
 * que tiene: reconocer un dedo es local.
 *
 * Nunca dos descargas a la vez (un [Mutex]): si una escritura falla, una descarga vieja que llega tarde no se guarda encima. Cada
 * descarga lleva la época con que empezó: si mientras bajaba se cerró la sesión o se cambió de sucursal, no escribe.
 */
@Singleton
class SincronizadorDeHuellas internal constructor(
    private val repo: DactilarRepository,
    private val huellas: HuellasDeLaSucursal,
    private val almacen: AlmacenDactilar,
    private val lector: LectorDeHuellas,
    /** Monotónico: el piso entre dos preguntas no se mueve con la hora de la computadora. */
    private val reloj: () -> Long,
    private val alcance: CoroutineScope,
) {
    @Inject
    constructor(repo: DactilarRepository, huellas: HuellasDeLaSucursal, almacen: AlmacenDactilar, lector: LectorDeHuellas) :
        this(repo, huellas, almacen, lector, SystemClock::elapsedRealtime, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    val caja: StateFlow<EstadoDeLaCaja> = repo.caja

    private val descarga = Mutex()
    private var ultimaPregunta: Pair<String, Long>? = null   // sucursal y cuándo; con el candado de [descarga]

    private var sondeo: Job? = null
    private var venueDelSondeo: String? = null

    /** Con sesión: ahora y cada [ParametrosDactilares.REFRESCO_MS], sólo con el lector listo. Otra vez con la misma sucursal no hace nada. */
    @Synchronized
    fun arrancar(venueId: String) {
        if (sondeo?.isActive == true && venueDelSondeo == venueId) return
        sondeo?.cancel()
        venueDelSondeo = venueId
        repo.revisarCaja(venueId)   // al abrir, con su lista guardada: activada aun sin red
        sondeo = alcance.launch {
            lector.estado.collectLatest { estado ->
                if (estado != EstadoDelLector.Listo) return@collectLatest
                while (true) {
                    try {
                        pedirAhora(venueId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "No se pudo pedir la lista de huellas (${e.javaClass.simpleName})")
                    }
                    delay(ParametrosDactilares.REFRESCO_MS)
                }
            }
        }
    }

    @Synchronized
    fun detener() {
        sondeo?.cancel()
        sondeo = null
        venueDelSondeo = null
    }

    /**
     * Baja la lista de [venueId] si cambió. No pregunta dos veces en [ParametrosDactilares.REFRESCO_AL_FALLAR_MS] salvo [forzar] (tras
     * registrar o quitar a alguien, o un `HUELLA_PIN_VIEJO`). Una caja sin activar no pregunta.
     *
     * true si al terminar la caja tiene la lista que el SERVIDOR dio por vigente; false si no se preguntó, no contestó, rechazó o la
     * lista no quedó guardada.
     */
    suspend fun pedirAhora(venueId: String, forzar: Boolean = false): Boolean = descarga.withLock {
        try {
            if (!almacen.disponible || !repo.estaActivada(venueId)) return@withLock false
            val t = reloj()
            val ultima = ultimaPregunta
            if (!forzar && ultima != null && ultima.first == venueId && t - ultima.second < ParametrosDactilares.REFRESCO_AL_FALLAR_MS) {
                return@withLock false
            }
            ultimaPregunta = venueId to t
            val epoca = almacen.epoca()   // después de mirar si está disponible
            when (val r = repo.huellas(venueId, huellas.version(venueId))) {
                is RespuestaDactilar.Bien -> {
                    val lista = r.valor
                    if (!lista.sinCambios) huellas.reemplazar(venueId, lista.version, lista.huellas, lista.total, epoca)
                    almacen.epoca() == epoca && huellas.version(venueId) >= lista.version
                }
                else -> false   // sin red se queda con la que tiene; los rechazos de la caja ya los atendió el repositorio
            }
        } finally {
            huellas.foto(venueId)   // leer la lista pone al día su aviso («No pude guardar las huellas…»)
        }
    }

    private companion object {
        const val TAG = "SincronizadorDeHuellas"
    }
}
