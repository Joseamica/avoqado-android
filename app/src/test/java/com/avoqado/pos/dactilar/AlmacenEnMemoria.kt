package com.avoqado.pos.dactilar

import java.util.concurrent.ConcurrentHashMap

/**
 * Un [AlmacenDactilar] de prueba: lo que guarda es su mapa, `guarda = false` es el disco que se niega y `abierto = false` el archivo
 * que no se pudo abrir ([disponible]). El mapa aguanta que el «SERVIDOR» de una prueba lo toque desde su hilo a media petición.
 */
internal class AlmacenEnMemoria : AlmacenDactilar {
    val datos: MutableMap<String, String> = ConcurrentHashMap()
    var guarda = true

    /** Cuántas de las próximas escrituras fallan antes de volver a aceptar. */
    var tropiezos = 0
    var abierto = true

    @Volatile
    var escrituras = 0
        private set

    @Volatile
    private var epocaActual = 0L

    /** Los hilos que lo abrieron (miraron [disponible] o leyeron) y el del último [vaciar]: el de verdad no va en el hilo de pantalla. */
    val hilosQueLeyeron: MutableSet<Thread> = ConcurrentHashMap.newKeySet()

    @Volatile
    var hiloDelVaciado: Thread? = null
        private set

    override val disponible: Boolean get() = abierto.also { hilosQueLeyeron += Thread.currentThread() }

    override fun leer(llave: String): String? {
        hilosQueLeyeron += Thread.currentThread()
        return datos[llave]
    }

    override fun escribir(llave: String, valor: String?): Boolean {
        if (!guarda || tropiezos-- > 0) return false
        if (valor == null) datos.remove(llave) else datos[llave] = valor
        escrituras++
        return true
    }

    override fun epoca(): Long = epocaActual

    override fun soltarOtrasSucursales(venueId: String, epocaEsperada: Long) {
        if (epocaEsperada == epocaActual) datos.keys.removeAll { LlavesDactilares.esDeOtraSucursal(it, venueId) }
    }

    override fun vaciar() {
        hiloDelVaciado = Thread.currentThread()
        datos.keys.removeAll { !LlavesDactilares.seConserva(it) }   // el lector y el secreto de cada sucursal se quedan
        epocaActual++
    }
}
