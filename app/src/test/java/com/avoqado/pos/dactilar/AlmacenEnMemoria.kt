package com.avoqado.pos.dactilar

/** Un [AlmacenDactilar] de prueba: lo que guarda es su mapa, y `guarda = false` es el disco que se niega. */
internal class AlmacenEnMemoria : AlmacenDactilar {
    val datos = mutableMapOf<String, String>()
    var guarda = true
    var escrituras = 0
        private set
    private var epocaActual = 0L

    override fun leer(llave: String): String? = datos[llave]

    override fun escribir(llave: String, valor: String?): Boolean {
        if (!guarda) return false
        if (valor == null) datos.remove(llave) else datos[llave] = valor
        escrituras++
        return true
    }

    override fun epoca(): Long = epocaActual

    override fun vaciar() {
        datos.keys.removeAll { it != LlavesDactilares.LECTOR_RUTA }   // el lector es de la computadora: se conserva
        epocaActual++
    }
}
