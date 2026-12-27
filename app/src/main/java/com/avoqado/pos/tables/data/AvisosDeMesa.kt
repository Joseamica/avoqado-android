package com.avoqado.pos.tables.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * hz:dcc82294:D6: lo que falló, no se supo o quedó en la cola de un cambio de la cuenta se queda aquí hasta que una pantalla lo TERMINA de
 * enseñar. Antes se quitaba al pintarlo y se perdía si la mesa se cerraba en ese instante, entraba otra persona, se cambiaba de cuenta u otro
 * aviso lo tapaba. Sólo en memoria: si la app muere se pierde el texto; lo que quedó en la cola está en disco.
 *
 * Cada aviso tiene un dueño: el gesto ([gesto]) que lo dejó. Mientras corre, sólo él lo dice, con sus palabras; si termina o lo cortan sin que
 * nadie lo leyera, lo dice la pantalla que esté.
 */
class AvisosDeMesa {
    enum class Tipo { RECHAZO, NEUTRAL, EN_LA_COLA }

    /** [venueId] null = se dice en cualquier sucursal. [de] = el gesto que lo dejó. [fila] = la de la cola donde quedó el cambio. */
    class Aviso(val texto: String, val tipo: Tipo, val venueId: String? = null, val orderId: String? = null, val de: Job? = null,
        val fila: String? = null)

    private val _lista = MutableStateFlow<List<Aviso>>(emptyList())
    val lista: StateFlow<List<Aviso>> = _lista.asStateFlow()

    /** Sube cuando puede haber algo que decir: llegó un aviso, o terminó el gesto que lo dejó. */
    private val _cambios = MutableStateFlow(0)
    val cambios: StateFlow<Int> = _cambios.asStateFlow()

    /** Las últimas filas que ya se resolvieron: la cola puede subir una antes de que quien la encoló alcance a dejar su aviso. */
    private val resueltas = MutableStateFlow<List<String>>(emptyList())

    fun dejar(aviso: Aviso) {
        _lista.update { it + aviso }
        if (aviso.fila in resueltas.value) return quitar(listOf(aviso)) // después de ponerlo: así ningún orden con [seResolvio] lo deja
        _cambios.update { it + 1 }
        aviso.de?.invokeOnCompletion { _cambios.update { it + 1 } }
    }
    fun quitar(cuales: Collection<Aviso>) { if (cuales.isNotEmpty()) _lista.update { it - cuales.toSet() } }
    /** Esa [fila] ya subió, se rechazó (queda en «Operaciones por revisar») o se quitó: «Se aplicará al sincronizar» dejó de ser cierto. */
    fun seResolvio(fila: String) {
        resueltas.update { (it + fila).takeLast(200) } // ponytail: bastan las recientes; entre encolar y dejar el aviso pasan milisegundos
        quitar(_lista.value.filter { it.fila == fila })
    }
}

/** Lo que alguien toca en una cuenta. Lo que se diga desde aquí dice los avisos que ESTE gesto dejó, y los de nadie más ([LectorDeAvisos]). */
fun CoroutineScope.gesto(bloque: suspend CoroutineScope.() -> Unit): Job = launch(QuienHabla(), block = bloque)

/** El gesto que corre en este hilo; null = lo que se dice no es de ninguno («Catálogo completo», «Ronda enviada»). */
private val hablando = ThreadLocal<Job?>()

private class QuienHabla : ThreadContextElement<Job?> {
    companion object Key : CoroutineContext.Key<QuienHabla>
    override val key: CoroutineContext.Key<*> get() = Key
    override fun updateThreadContext(context: CoroutineContext): Job? = hablando.get().also { hablando.set(context[Job]) }
    override fun restoreThreadContext(context: CoroutineContext, oldState: Job?) = hablando.set(oldState)
}

/**
 * Lo que UNA pantalla dice de [avisos]; cada una (la mesa, el plano) tiene el suyo. Un aviso sale de la lista sólo con [seLeyo] o [dichos]: si la
 * pantalla se cierra, deja de verse u otro mensaje lo tapa antes, sigue ahí para la siguiente. Se usa en el hilo principal.
 */
class LectorDeAvisos(private val avisos: AvisosDeMesa) {
    /** Lo que dice el mensaje que está en la pantalla. */
    private var diciendo = emptySet<AvisosDeMesa.Aviso>()

    /** Cambia con cada mensaje que dice un aviso: dos con el mismo texto son dos, cada uno con su propio tiempo para leerse. */
    private val _numero = MutableStateFlow(0)
    val numero: StateFlow<Int> = _numero.asStateFlow()

    /** Los avisos del gesto que está hablando. */
    fun mios(): Set<AvisosDeMesa.Aviso> = hablando.get()?.let { yo -> avisos.lista.value.filter { it.de === yo }.toSet() }.orEmpty()

    /** Un mensaje nuevo en la pantalla: dice [cuales]. Lo que decía el que tapó, si no se leyó, vuelve a quedar pendiente. */
    fun seDice(cuales: Set<AvisosDeMesa.Aviso>) { diciendo = cuales; if (cuales.isNotEmpty()) _numero.value++ }
    /** El mensaje que está en la pantalla dice algún aviso. */
    val diceAlgo: Boolean get() = diciendo.isNotEmpty()
    /** El mensaje se quitó solo o lo quitaron. */
    fun seLeyo() { avisos.quitar(diciendo); diciendo = emptySet() }
    /** Los del gesto que está hablando se dijeron de otro modo (en la hoja, en una ventana). */
    fun dichos() = avisos.quitar(mios())
    /** Todo lo que decía el mensaje ya se leyó en otra pantalla o ya se resolvió: al volver a verse esta, sobra. */
    fun yaSobra(): Boolean = diciendo.isNotEmpty() && diciendo.none { it in avisos.lista.value }

    class Pendiente(val avisos: Set<AvisosDeMesa.Aviso>) {
        val esRechazo = avisos.any { it.tipo == AvisosDeMesa.Tipo.RECHAZO }
        /** Los que se juntaron se leen juntos, lo que no se pudo primero; dos iguales, una vez. */
        val texto = avisos.sortedBy { it.tipo != AvisosDeMesa.Tipo.RECHAZO }.map { it.texto }.distinct().joinToString("\n")
    }

    /** Lo que nadie ha terminado de leer de lo que esta pantalla puede decir ([cuales]), sin lo de un gesto que todavía corre. */
    fun pendiente(cuales: (AvisosDeMesa.Aviso) -> Boolean): Pendiente? =
        avisos.lista.value.filter { it.de?.isActive != true && cuales(it) }.takeIf { it.isNotEmpty() }?.let { Pendiente(it.toSet()) }
}
