package com.avoqado.pos.dactilar

import android.os.SystemClock
import android.util.Log
import com.avoqado.pos.core.util.ConnectivityMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tiene al día la lista de huellas de la sucursal en esta caja (hz:45c542ef:D1): la baja al arrancar la sesión (aunque no haya
 * lector: así se entera de un `HUELLA_APARATO` y poda la cajita), al volver la red, cada [ParametrosDactilares.REFRESCO_MS] mientras
 * el lector está listo, y cuando alguien la pide ([pedirAhora]). Sin red se queda con la que tiene: reconocer un dedo es local.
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
    /** Hay red y el SERVIDOR contesta (el de [ConnectivityMonitor]): al pasar a true se pide la lista. */
    private val enLinea: Flow<Boolean> = emptyFlow(),
) {
    @Inject
    constructor(
        repo: DactilarRepository,
        huellas: HuellasDeLaSucursal,
        almacen: AlmacenDactilar,
        lector: LectorDeHuellas,
        conexion: ConnectivityMonitor,
    ) : this(
        repo, huellas, almacen, lector, SystemClock::elapsedRealtime, CoroutineScope(SupervisorJob() + Dispatchers.IO),
        combine(conexion.isConnected, conexion.isServerReachable) { red, servidor -> red && servidor },
    )

    val caja: StateFlow<EstadoDeLaCaja> = repo.caja

    private val descarga = Mutex()

    @Volatile
    private var ultimaPregunta: Pair<String, Long>? = null   // sucursal y cuándo; con el candado de [descarga] ([detener] la olvida)

    private var sondeo: Job? = null
    private var venueDelSondeo: String? = null

    /**
     * Con sesión: una vez al arrancar (aunque no haya lector), al volver la red y cada [ParametrosDactilares.REFRESCO_MS] con el lector
     * listo; las tres respetan el piso de [pedirAhora]. Antes suelta la lista y la cajita de cualquier otra sucursal. Otra vez con la
     * misma sucursal no hace nada.
     */
    @Synchronized
    fun arrancar(venueId: String) {
        if (sondeo?.isActive == true && venueDelSondeo == venueId) return
        sondeo?.cancel()
        venueDelSondeo = venueId
        sondeo = alcance.launch {
            // Codex windows r2 #6: un apagón entre guardar la sesión de esta sucursal y vaciar dejaba las huellas de la anterior. Si
            // mientras tanto se cambia de sucursal (otra época, u otra sesión), no se suelta nada: la nueva arranca su propio sondeo.
            // Aquí y no en quien llama: en ANDROID es el hilo de pantalla y esto es lo primero que abre el archivo cifrado (menor 4).
            val epoca = almacen.epoca()
            if (repo.esDeLaSesion(venueId)) almacen.soltarOtrasSucursales(venueId, epoca)
            repo.revisarCaja(venueId)   // al abrir, con su lista guardada: activada aun sin red
            // Al volver la red (Codex windows r1 #3): una baja hecha mientras tanto llega sin esperar al siguiente minuto.
            launch { enLinea.distinctUntilChanged().drop(1).filter { it }.collect { preguntar(venueId) } }
            preguntar(venueId)   // aunque no haya lector: recibe `HUELLA_APARATO` y poda la cajita (revisión final, menor 3)
            lector.estado.collectLatest { estado ->
                if (estado != EstadoDelLector.Listo) return@collectLatest
                while (true) {
                    preguntar(venueId)
                    delay(ParametrosDactilares.REFRESCO_MS)
                }
            }
        }
    }

    /** La sesión se terminó o cambió de sucursal: se acaba el sondeo, y la siguiente sesión pregunta enseguida (sin el piso de 30 s). */
    @Synchronized
    fun detener() {
        sondeo?.cancel()
        sondeo = null
        venueDelSondeo = null
        ultimaPregunta = null
    }

    /** [pedirAhora] sin que una falla corte el sondeo. */
    private suspend fun preguntar(venueId: String) {
        try {
            pedirAhora(venueId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo pedir la lista de huellas (${e.javaClass.simpleName})")
        }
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
            almacen.terminarElVaciado()   // un vaciado que el disco no dejó hacer se reintenta antes de rendirse (Codex windows r2 #4)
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
                    // Codex windows r1 #4: el sondeo de la sucursal anterior pudo preguntar ya con la época nueva; su lista no se guarda.
                    if (!repo.esDeLaSesion(venueId)) return@withLock false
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
