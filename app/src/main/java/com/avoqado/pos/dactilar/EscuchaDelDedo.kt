package com.avoqado.pos.dactilar

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/**
 * Quién se queda con el lector cuando hay dos teclados en pantalla: el candado va encima de todos. [REGISTRO] es la página que toma
 * las muestras de un dedo nuevo ([EscuchaDelDedo.conElLector]): mientras tanto ningún teclado escucha (si el candado tapa la página,
 * la alta se abandona y lo suelta).
 */
enum class Prioridad { TECLADO, CANDADO, REGISTRO }

/** La línea del dedo arriba del teclado de PIN. */
enum class AvisoDelDedo(val texto: String) {
    PON_TU_DEDO("Pon tu dedo o escribe tu PIN"),
    NO_TE_RECONOCI("No reconocí tu huella. Intenta otra vez o escribe tu PIN."),

    /** [ParametrosDactilares.FALLOS_SEGUIDOS] fallos seguidos: el dedo descansa la pausa (sesión del dedo, 9-dic: la causa se dice). */
    PAUSA_POR_FALLOS(
        "No reconocí tu huella. Escribe tu PIN (el dedo vuelve en ${ParametrosDactilares.PAUSA_TRAS_FALLOS_MS / 1_000} s)",
    ),

    /** Empate entre dos personas: el dedo descansa la misma pausa. */
    PAUSA_POR_EMPATE("No pude distinguir tu huella. Escribe tu PIN"),
    ;

    val esPausa get() = this == PAUSA_POR_FALLOS || this == PAUSA_POR_EMPATE
}

/**
 * Escucha el lector de huellas mientras hay un teclado de PIN en pantalla y reconoce a la persona contra la lista de la sucursal, aquí
 * y sin red (hz:45c542ef:D1). Qué PIN se manda por ella lo decide [DedoAPin].
 *
 * - Escucha UN teclado a la vez: el de mayor [Prioridad]; entre iguales, el más reciente. Si llega otro con más derecho (el candado
 *   encima de «Cambiar usuario»), la toma del de abajo se suelta al momento y el dedo es del de arriba; al irse, se le devuelve.
 * - Escucha con el lector listo y la caja activada, aunque la lista esté vacía: un dedo que no reconoce pide la lista
 *   ([SincronizadorDeHuellas.pedirAhora], máx. 1 cada 30 s) y se compara una vez más (alguien recién registrado en otra caja). A la
 *   lista se le espera a lo más [ESPERA_DE_LA_LISTA_MS]: con el SERVIDOR colgado, «No reconocí» sale y el lector vuelve a escuchar
 *   enseguida. La línea del dedo se pinta sólo con [disponible].
 * - [ParametrosDactilares.FALLOS_SEGUIDOS] fallos seguidos, o un empate, piden el PIN por [ParametrosDactilares.PAUSA_TRAS_FALLOS_MS]: en
 *   ese tiempo el dedo no se lee. Seguidos = cada uno a menos de esa pausa del anterior; uno más viejo ya no cuenta. Los fallos son de
 *   la caja, no de un teclado: cerrar y abrir el teclado no los borra.
 * - Una toma cuyo teclado ya cerró (o que otro teclado le quitó) se descarta: nunca llama a `alReconocer`.
 * - Nunca lanza hacia el teclado: lo que falla al comparar es «No reconocí» y el PIN sigue a la mano.
 */
@Singleton
class EscuchaDelDedo internal constructor(
    private val lector: LectorDeHuellas,
    private val comparador: ComparadorDeHuellas,
    private val huellas: HuellasDeLaSucursal,
    private val sincronizador: SincronizadorDeHuellas,
    /** Monotónico, como el del [SincronizadorDeHuellas]: la pausa no se mueve con la hora de la computadora. */
    private val reloj: () -> Long,
    private val alcance: CoroutineScope,
    /** Donde se saca la plantilla y se compara (y se baja la lista): nunca en el hilo de la pantalla. */
    private val trabajo: CoroutineContext,
) {
    @Inject
    constructor(
        lector: LectorDeHuellas,
        comparador: ComparadorDeHuellas,
        huellas: HuellasDeLaSucursal,
        sincronizador: SincronizadorDeHuellas,
    ) : this(
        lector, comparador, huellas, sincronizador,
        SystemClock::elapsedRealtime, CoroutineScope(SupervisorJob() + Dispatchers.IO), Dispatchers.Default,
    )

    /** Un teclado que quiere el dedo. Por identidad: dos teclados iguales son dos suscriptores. */
    private class Suscriptor(val prioridad: Prioridad, val orden: Long)

    private val suscriptores = MutableStateFlow<List<Suscriptor>>(emptyList())

    /** Cuántos teclados piden el lector ahora (para las pruebas: saber que uno ya pidió su turno, sin esperar a ciegas). */
    internal val cuantosEscuchan: Int get() = suscriptores.value.size
    private val orden = AtomicLong()

    @Volatile
    private var fallos = 0

    @Volatile
    private var ultimoFallo = 0L   // en el tiempo de [reloj]

    @Volatile
    private var pausaHasta = 0L   // en el tiempo de [reloj]

    @Volatile
    private var causaDeLaPausa = AvisoDelDedo.PAUSA_POR_FALLOS   // lo que dice todo teclado mientras dura la pausa

    private val disponibles = ConcurrentHashMap<String, StateFlow<Boolean>>()

    /** Lector listo, caja activada y al menos una huella de [venueId]: la línea del dedo se pinta. Uno por sucursal, siempre al día. */
    fun disponible(venueId: String): StateFlow<Boolean> = disponibles.computeIfAbsent(venueId) {
        combine(lector.estado, sincronizador.caja, huellas.cambios) { estado, caja, _ ->
            estado == EstadoDelLector.Listo && caja == EstadoDeLaCaja.Activada && huellas.de(venueId).isNotEmpty()
        }.stateIn(alcance, SharingStarted.Eagerly, false)
    }

    /**
     * Mientras se recolecta, este teclado quiere el dedo; al dejar de recolectar (el teclado cerró) lo suelta. Emite la línea del dedo
     * y llama a [alReconocer] con quien puso el dedo, en el mismo hilo en que se recolecta. [alLeer] `true` en cuanto hay una toma y se
     * empieza a comparar, y `false` al terminar, después del desenlace (la huella del teclado se llena mientras tanto; T4, 9-dic).
     */
    fun escuchar(
        venueId: String,
        prioridad: Prioridad,
        alLeer: (Boolean) -> Unit = {},
        alReconocer: (HuellaDeLaSucursal) -> Unit,
    ): Flow<AvisoDelDedo> = flow {
        val yo = Suscriptor(prioridad, orden.incrementAndGet())
        suscriptores.update { it + yo }
        try {
            var ultimo: AvisoDelDedo? = null
            while (true) {
                turno(yo).first { it }
                val restante = pausaHasta - reloj()
                if (restante > 0) {
                    val causa = causaDeLaPausa
                    if (ultimo != causa) emit(causa.also { ultimo = it })
                    delay(minOf(restante, REVISAR_PAUSA_MS))   // con [reloj]: la pausa se mide igual que se puso
                    continue
                }
                if (ultimo == null || ultimo?.esPausa == true) emit(AvisoDelDedo.PON_TU_DEDO.also { ultimo = it })

                val imagen = capturarEnTurno(yo) ?: continue
                if (!esDueno(yo)) continue   // otro teclado se quedó con el lector a media toma
                alLeer(true)
                try {
                    when (val r = reconocer(venueId, imagen)) {
                        is Identificacion.Persona -> {
                            fallos = 0
                            if (ultimo != AvisoDelDedo.PON_TU_DEDO) emit(AvisoDelDedo.PON_TU_DEDO.also { ultimo = it })
                            currentCoroutineContext().ensureActive()   // el teclado cerró mientras se comparaba: se descarta
                            if (esDueno(yo)) alReconocer(r.huella)
                        }
                        Identificacion.Empate -> pausar(AvisoDelDedo.PAUSA_POR_EMPATE)
                        Identificacion.NoReconocida -> if (contarFallo() >= ParametrosDactilares.FALLOS_SEGUIDOS) {
                            pausar(AvisoDelDedo.PAUSA_POR_FALLOS)
                        } else {
                            emit(AvisoDelDedo.NO_TE_RECONOCI.also { ultimo = it })
                        }
                    }
                } finally {
                    alLeer(false)
                }
            }
        } finally {
            suscriptores.update { it - yo }
        }
    }

    /**
     * Mientras corre [bloque], el lector es de quien registra un dedo: ningún teclado lo escucha (la toma que tenía en curso se suelta
     * al momento) y [bloque] captura directo del [LectorDeHuellas]. Al terminar o cancelarse, el teclado de arriba vuelve a escuchar.
     */
    suspend fun <T> conElLector(bloque: suspend () -> T): T {
        val yo = Suscriptor(Prioridad.REGISTRO, orden.incrementAndGet())
        suscriptores.update { it + yo }
        try {
            return bloque()
        } finally {
            suscriptores.update { it - yo }
        }
    }

    /** Un fallo más; si el anterior fue hace más de la pausa, la cuenta empieza otra vez. */
    private fun contarFallo(): Int {
        val ahora = reloj()
        if (ahora - ultimoFallo > ParametrosDactilares.PAUSA_TRAS_FALLOS_MS) fallos = 0
        ultimoFallo = ahora
        return ++fallos
    }

    private fun pausar(causa: AvisoDelDedo) {
        fallos = 0
        causaDeLaPausa = causa   // antes que [pausaHasta]: quien vea la pausa ya ve su causa
        pausaHasta = reloj() + ParametrosDactilares.PAUSA_TRAS_FALLOS_MS
    }

    private fun dueno(lista: List<Suscriptor>): Suscriptor? = lista.maxWithOrNull(compareBy({ it.prioridad }, { it.orden }))

    private fun esDueno(yo: Suscriptor) = dueno(suscriptores.value) === yo

    /** true mientras [yo] es quien escucha y se puede escuchar. */
    private fun turno(yo: Suscriptor): Flow<Boolean> = combine(suscriptores, lector.estado, sincronizador.caja) { lista, estado, caja ->
        dueno(lista) === yo && estado == EstadoDelLector.Listo && caja == EstadoDeLaCaja.Activada
    }

    /** Una toma, o null si no pusieron el dedo a tiempo o si se acabó el turno de [yo] mientras esperaba (se suelta al momento). */
    private suspend fun capturarEnTurno(yo: Suscriptor): ImagenDeHuella? = coroutineScope {
        val toma = async {
            try {
                lector.capturar(ESPERA_DE_UNA_TOMA_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {   // el lector promete no lanzar; si lo hace, el teclado sigue con su PIN
                Log.w(TAG, "El lector de huellas falló al tomar (${e.javaClass.simpleName})")
                null
            }
        }
        val fin = async { turno(yo).first { !it } }
        select<ImagenDeHuella?> {
            toma.onAwait { it }
            fin.onAwait { null }
        }.also { coroutineContext.cancelChildren() }
    }

    /** Sin la persona en la lista, la pide una vez y vuelve a comparar si cambió. Lo que falla al comparar es [Identificacion.NoReconocida]. */
    private suspend fun reconocer(venueId: String, imagen: ImagenDeHuella): Identificacion = withContext(trabajo) {
        try {
            val sonda = comparador.plantilla(imagen)
            val primera = huellas.identificar(venueId, sonda)
            if (primera != Identificacion.NoReconocida) return@withContext primera
            val antes = huellas.version(venueId)
            // Alguien recién registrado en otra caja. Al vencer se cancela: suelta la descarga y la petición, y el piso de 30 s ya quedó
            // puesto, así que los siguientes dedos no vuelven a preguntar.
            withTimeoutOrNull(ESPERA_DE_LA_LISTA_MS) { sincronizador.pedirAhora(venueId) }
            if (huellas.version(venueId) == antes) primera else huellas.identificar(venueId, sonda)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo comparar el dedo (${e.javaClass.simpleName})")   // nunca la toma ni la plantilla
            Identificacion.NoReconocida
        }
    }

    private companion object {
        const val TAG = "EscuchaDelDedo"

        /** Cada cuánto vuelve a armar la espera del lector si nadie pone el dedo (el lector ya espera por tramos de 1 s). */
        const val ESPERA_DE_UNA_TOMA_MS = 10_000L

        /** Cada cuánto mira si ya terminó la pausa. */
        const val REVISAR_PAUSA_MS = 1_000L

        /** Lo más que un dedo no reconocido espera la lista del SERVIDOR antes de decir «No reconocí» y volver a escuchar. */
        const val ESPERA_DE_LA_LISTA_MS = 2_000L
    }
}
