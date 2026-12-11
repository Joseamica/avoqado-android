package com.avoqado.lector4500

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

/**
 * Hace como si hubiera un 4500 conectado, repitiendo una grabación real (pcapng de usbmon, tipo 220).
 * Comprueba que el lector escriba lo mismo que la grabación y contesta lo que el aparato contestó.
 * La llave se simula como el aparato: llave real = respuesta grabada XOR semilla grabada.
 */
internal class TransporteGrabado(pcapng: ByteArray) : Transporte {
    private val lecturas = HashMap<Int, ArrayDeque<ByteArray>>()
    private val escriturasEsperadas = ArrayList<Pair<Int, ByteArray>>()
    private val interrupciones = ArrayDeque<ByteArray>()
    private val imagenes = ArrayDeque<ByteArray>()
    private val diferencias = ArrayList<String>()
    private var indiceEscritura = 0
    private val llaveReal: Int
    private var semillaNuestra = 0

    init {
        val b = ByteBuffer.wrap(pcapng).order(LITTLE_ENDIAN)
        val registroDe = HashMap<Long, Int>()
        var semillaGrabada: Int? = null
        var llaveGrabada: ByteArray? = null
        var off = 0
        while (off < b.limit()) {
            val tipo = b.getInt(off)
            val largo = b.getInt(off + 4)
            if (tipo == 6) { // Enhanced Packet Block: el paquete empieza 28 bytes adentro, con la cabecera de usbmon (64)
                val cap = b.getInt(off + 8 + 12)
                val p = off + 8 + 20
                val id = b.getLong(p)
                val ev = b.get(p + 8).toInt().toChar()
                val xfer = b.get(p + 9).toInt() and 0xff
                val ep = b.get(p + 10).toInt() and 0xff
                val datos = pcapng.copyOfRange(p + 64, p + cap)
                if (xfer == 2) {
                    val reqType = b.get(p + 40).toInt() and 0xff
                    val req = b.get(p + 41).toInt() and 0xff
                    val reg = b.getShort(p + 42).toInt() and 0xffff
                    if (ev == 'S') {
                        registroDe[id] = if (reqType == 0xc0 && req == 0x04) reg else -1
                        if (reqType == 0x40 && req == 0x04) {
                            escriturasEsperadas += reg to datos
                            if (reg == 0x33) semillaGrabada = ByteBuffer.wrap(datos, 1, 4).order(LITTLE_ENDIAN).int
                        }
                    } else if (ev == 'C' && (ep and 0x80) != 0) {
                        val r = registroDe[id]
                        if (r != null && r >= 0) {
                            lecturas.getOrPut(r) { ArrayDeque() } += datos
                            if (r == 0x34) llaveGrabada = datos
                        }
                    }
                } else if (ev == 'C' && xfer == 1 && datos.isNotEmpty()) {
                    interrupciones += datos
                } else if (ev == 'C' && xfer == 3) {
                    imagenes += datos
                }
            }
            off += largo
        }
        val llave = checkNotNull(llaveGrabada) { "La grabación no trae la llave" }
        llaveReal = ByteBuffer.wrap(llave).order(LITTLE_ENDIAN).int xor checkNotNull(semillaGrabada) { "La grabación no trae la semilla" }
    }

    override fun leerRegistros(registro: Int, cuantos: Int): ByteArray {
        if (registro == 0x34) {
            lecturas[0x34]?.removeFirstOrNull()
            return ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(llaveReal xor semillaNuestra).array()
        }
        val q = lecturas[registro]
        check(!q.isNullOrEmpty()) { "La grabación no tiene otra lectura del registro ${Integer.toHexString(registro)}" }
        val v = if (q.size > 1) q.removeFirst() else q.first()
        if (v.size != cuantos) diferencias += "lectura de ${Integer.toHexString(registro)}: pedí $cuantos, grabado ${v.size}"
        return v
    }

    override fun escribirRegistros(registro: Int, valores: ByteArray) {
        if (registro == 0x33) semillaNuestra = ByteBuffer.wrap(valores, 1, 4).order(LITTLE_ENDIAN).int
        if (indiceEscritura >= escriturasEsperadas.size) {
            diferencias += "escritura de más: ${Integer.toHexString(registro)}"
            return
        }
        val (esperado, datos) = escriturasEsperadas[indiceEscritura++]
        // La semilla es al azar: de 0x33 sólo se compara el número de llave.
        val igual = esperado == registro && if (registro == 0x33) valores[0] == datos[0] else valores.contentEquals(datos)
        if (!igual) diferencias += "escritura $indiceEscritura: esperaba ${Integer.toHexString(esperado)}=${hexs(datos)}, " +
            "hice ${Integer.toHexString(registro)}=${hexs(valores)}"
    }

    override fun leerInterrupcion(ms: Int): ByteArray? = interrupciones.removeFirstOrNull()

    override fun leerImagen(largoMaximo: Int, ms: Int): ByteArray =
        checkNotNull(imagenes.removeFirstOrNull()) { "La grabación ya no tiene imágenes" }

    fun diferencias(): List<String> {
        val faltan = escriturasEsperadas.size - indiceEscritura
        return if (faltan > 0) diferencias + "faltaron $faltan escrituras de la grabación" else diferencias.toList()
    }

    override fun close() {}
}
