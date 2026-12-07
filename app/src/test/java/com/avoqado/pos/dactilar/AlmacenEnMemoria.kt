package com.avoqado.pos.dactilar

import java.util.concurrent.ConcurrentHashMap

/**
 * Un [AlmacenDactilar] de prueba: lo que guarda es su mapa, `guarda = false` es el disco que se niega y `abierto = false` el archivo
 * que no se pudo abrir ([disponible]). El mapa aguanta que el «SERVIDOR» de una prueba lo toque desde su hilo a media petición.
 */
internal class AlmacenEnMemoria : AlmacenDactilar {
    val datos: MutableMap<String, String> = ConcurrentHashMap()
    var guarda = true
    var abierto = true

    @Volatile
    var escrituras = 0
        private set

    @Volatile
    private var epocaActual = 0L

    override val disponible: Boolean get() = abierto

    override fun leer(llave: String): String? = datos[llave]

    override fun escribir(llave: String, valor: String?): Boolean {
        if (!guarda) return false
        if (valor == null) datos.remove(llave) else datos[llave] = valor
        escrituras++
        return true
    }

    override fun epoca(): Long = epocaActual

    override fun vaciar() {
        datos.keys.removeAll { !LlavesDactilares.seConserva(it) }   // el lector y el secreto de cada sucursal se quedan
        epocaActual++
    }
}
