package com.avoqado.lector4500

/** Lo único que el lector necesita del cable USB. Hay dos: el USB real y, en las pruebas, una grabación que se repite. */
interface Transporte : AutoCloseable {
    /** Petición de control «vendor» de lectura: bRequest 0x04, wValue = registro. */
    fun leerRegistros(registro: Int, cuantos: Int): ByteArray

    /** Petición de control «vendor» de escritura: bRequest 0x04, wValue = registro. */
    fun escribirRegistros(registro: Int, valores: ByteArray)

    /** Lee la interrupción 0x81 (64 bytes). Devuelve null si no llegó nada en ese tiempo. */
    fun leerInterrupcion(ms: Int): ByteArray?

    /** Lee la imagen por el canal 0x82. */
    fun leerImagen(largoMaximo: Int, ms: Int): ByteArray

    override fun close()
}
