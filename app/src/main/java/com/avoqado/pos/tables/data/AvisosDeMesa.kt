package com.avoqado.pos.tables.data

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * hz:dcc82294:D6: lo que falló, no se supo o quedó en la cola de un cambio de la cuenta se queda aquí hasta que una pantalla lo TERMINA de
 * enseñar. Antes se quitaba al pintarlo y se perdía si la mesa se cerraba en ese instante, entraba otra persona, se cambiaba de cuenta u otro
 * aviso lo tapaba. Sólo en memoria: si la app muere se pierde el texto; lo que quedó en la cola está en disco.
 */
class AvisosDeMesa {
    enum class Tipo { RECHAZO, NEUTRAL, EN_LA_COLA }

    /** [venueId] null = se dice en cualquier sucursal. [de] = la corrutina que lo tocó: con ella, quien la lanzó reconoce el suyo. */
    class Aviso(val texto: String, val tipo: Tipo, val venueId: String? = null, val orderId: String? = null, val de: Job? = null)

    private val _lista = MutableStateFlow<List<Aviso>>(emptyList())
    val lista: StateFlow<List<Aviso>> = _lista.asStateFlow()

    fun dejar(aviso: Aviso) = _lista.update { it + aviso }
    fun quitar(cuales: Collection<Aviso>) { if (cuales.isNotEmpty()) _lista.update { it - cuales.toSet() } }
}

/**
 * Lo que UNA pantalla dice de [avisos]; cada una (la mesa, el plano) tiene el suyo. Un aviso sale de la lista sólo con [seLeyo] o [dichos]: si la
 * pantalla se cierra o deja de verse antes, sigue ahí para la siguiente. Se usa en el hilo principal.
 */
class LectorDeAvisos(private val avisos: AvisosDeMesa) {
    /** Lo que dejó algo que se tocó AQUÍ y esta pantalla todavía va a decir con sus palabras. */
    private var porDecir = emptySet<AvisosDeMesa.Aviso>()
    /** Lo que dice el mensaje que está en la pantalla. */
    private var diciendo = emptySet<AvisosDeMesa.Aviso>()

    /** Corre [cambio]; lo que deje en la lista lo dirá quien lo tocó. */
    suspend fun <T> conLosDe(cambio: suspend () -> T): T {
        val yo = currentCoroutineContext()[Job]
        return cambio().also { porDecir = porDecir + avisos.lista.value.filter { it.de != null && it.de === yo && it !in diciendo } }
    }

    /** Un mensaje nuevo en la pantalla: dice [cuales]. Lo que decía el que tapó, si no se leyó, vuelve a quedar pendiente. */
    fun seDice(cuales: Set<AvisosDeMesa.Aviso> = porDecir) { diciendo = cuales; porDecir = porDecir - cuales }
    /** El mensaje se quitó solo o lo quitaron. */
    fun seLeyo() { avisos.quitar(diciendo); diciendo = emptySet() }
    /** Lo que faltaba por decir se dijo de otro modo (en la hoja, en una ventana). */
    fun dichos() { avisos.quitar(porDecir); porDecir = emptySet() }
    /** Ya no hay dónde decirlo con las palabras de quien lo tocó: queda pendiente como los demás. */
    fun soltar() { porDecir = emptySet() }

    class Pendiente(val avisos: Set<AvisosDeMesa.Aviso>) {
        val esRechazo = avisos.any { it.tipo == AvisosDeMesa.Tipo.RECHAZO }
        /** Los que se juntaron se leen juntos, lo que no se pudo primero; dos iguales, una vez. */
        val texto = avisos.sortedBy { it.tipo != AvisosDeMesa.Tipo.RECHAZO }.map { it.texto }.distinct().joinToString("\n")
    }

    /** Lo que nadie ha terminado de leer de lo que esta pantalla puede decir ([cuales]). Con la cola vacía, «Se aplicará…» ya no es cierto. */
    fun pendiente(colaVacia: () -> Boolean, cuales: (AvisosDeMesa.Aviso) -> Boolean): Pendiente? {
        val sueltos = avisos.lista.value.filter { it !in porDecir && cuales(it) }
        val yaSubio = sueltos.filter { it.tipo == AvisosDeMesa.Tipo.EN_LA_COLA }.takeIf { it.isNotEmpty() && colaVacia() }.orEmpty()
        avisos.quitar(yaSubio)
        return (sueltos - yaSubio.toSet()).takeIf { it.isNotEmpty() }?.let { Pendiente(it.toSet()) }
    }
}
