package com.avoqado.lector4500

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Lector DigitalPersona U.are.U 4500 (USB 05ba:000a) sin el kit del fabricante.
 *
 * El protocolo sale del driver abierto «uru4000» de libfprint (LGPL-2.1, ver LICENCIA.md) y de su grabación pública de un
 * 4500 (tests/uru4000-4500). Pasos: encender (registro 0x07), esperar el dedo (modo 0x10 + interrupción 0x0101),
 * capturar (canal 0x82 + modo 0x20), pedir la llave (0x33 / 0x34), descifrar y esperar que retire el dedo (0x12).
 */
class Lector4500(private val usb: Transporte, private val log: (String) -> Unit = {}) {
    private val azar = SecureRandom()
    private val hilo = Executors.newSingleThreadExecutor { r -> Thread(r, "lector-imagen").apply { isDaemon = true } }

    /**
     * Ya se le dijo «espera el dedo» y no ha llegado. La caja espera en tramos de 1 s: volver a escribirlo en cada tramo hacía
     * parpadear la luz y perdía el dedo que llegaba justo en ese momento (sesión del dedo, 9-dic). Se arma una vez por espera.
     */
    @Volatile private var esperandoDedo = false

    /** Enciende el lector igual que libfprint: lo reinicia si hace falta, lo apaga y lo vuelve a prender. */
    fun arrancar(): String {
        var hw = leer1(REG_HWSTAT)
        log("hwstat inicial ${hex(hw)}")
        if ((hw and 0x84) == 0x84) {
            log("el lector pide reinicio")
            escribir1(REG_HWSTAT, hw and 0x0f)
            var intentos = 0
            while (intentos++ < 100 && (hw and 0x01) == 0) {
                hw = leer1(REG_HWSTAT)
                if ((hw and 0x01) == 0) Thread.sleep(10)
            }
            check((hw and 0x01) != 0) { "No se pudo reiniciar el lector (hwstat ${hex(hw)})" }
        }
        val encender = hw and 0x0f
        if ((hw and 0x80) == 0) escribir1(REG_HWSTAT, hw or 0x80) // apagar antes de prender
        var prendido = false
        var intentos = 0
        while (intentos++ < 100 && !prendido) {
            escribir1(REG_HWSTAT, encender)
            hw = leer1(REG_HWSTAT)
            prendido = (hw and 0x80) == 0
            if (!prendido) Thread.sleep(10)
        }
        check(prendido) { "El lector no encendió (hwstat ${hex(hw)})" }
        if (!esperarInterrupcion(IRQ_ENCENDIDO, 1_500)) log("aviso: no llegó la interrupción de encendido (56aa); sigo")
        val version = hexs(usb.leerRegistros(REG_INFO, 16))
        log("información del lector $version")
        return version
    }

    /** Espera un dedo hasta [segundos], toma la imagen 384×290 en gris, la descifra y espera a que lo retire. */
    fun capturar(segundos: Int): ByteArray {
        if (!esperandoDedo) {
            escribir1(REG_MODO, MODO_ESPERA_DEDO)
            esperandoDedo = true
        }
        if (!esperarInterrupcion(IRQ_DEDO_PUESTO, segundos * 1000)) throw TiempoAgotado()
        esperandoDedo = false
        val imagen = hilo.submit(Callable { usb.leerImagen(CABECERA + ALTO * ANCHO, 5_000) })
        Thread.sleep(20) // la lectura del canal de imagen va antes del cambio de modo, como en la grabación
        escribir1(REG_MODO, MODO_CAPTURA)
        val cruda = imagen.get(8, TimeUnit.SECONDS)
        log("imagen cruda: ${cruda.size} bytes")
        val lista = descifrar(cruda)
        escribir1(REG_MODO, MODO_ESPERA_RETIRO)
        if (!esperarInterrupcion(IRQ_DEDO_RETIRADO, 10_000)) log("aviso: no se vio retirar el dedo")
        return lista
    }

    fun apagar() {
        esperandoDedo = false
        try {
            escribir1(REG_MODO, MODO_APAGADO)
        } catch (e: Exception) {
            log("no se pudo apagar: $e")
        }
        hilo.shutdownNow()
    }

    /** Arma la imagen final: descifra cada bloque, la acomoda, invierte colores y voltea (como libfprint). */
    private fun descifrar(img: ByteArray): ByteArray {
        check(img.size >= CABECERA) { "Imagen vacía (${img.size} bytes)" }
        val renglones = (img[4].toInt() and 0xff) or ((img[5].toInt() and 0xff) shl 8)
        var numeroDeLlave = img[6].toInt() and 0xff
        check(renglones < ALTO && img.size >= renglones * ANCHO + CABECERA) {
            "Imagen incompleta: $renglones renglones, ${img.size} bytes"
        }
        val banderas = IntArray(15) { img[16 + 2 * it].toInt() and 0xff }
        val lineas = IntArray(15) { img[17 + 2 * it].toInt() and 0xff }
        val datos = ByteArray(ALTO * ANCHO)
        img.copyInto(datos, 0, CABECERA, CABECERA + minOf(datos.size, img.size - CABECERA))

        var llave = pedirLlave(numeroDeLlave)
        var hechas = 0
        for (b in 0 until 15) {
            val f = banderas[b]
            val n = lineas[b]
            if (hechas >= renglones || n == 0) break
            if ((f and 0x80) != 0) { // el lector cambió de llave a media imagen
                numeroDeLlave++
                llave = pedirLlave(numeroDeLlave)
            }
            when (f and 0x06) {
                0x02 -> llave = descifrarBloque(datos, hechas * ANCHO, ANCHO * n, llave)
                0x00 -> repeat(ANCHO * n) { llave = siguienteLlave(llave) }
            }
            if ((f and 0x01) == 0) hechas += n
        }

        val armada = ByteArray(ALTO * ANCHO)
        var destino = 0
        var origen = 0
        for (b in 0 until 15) {
            val n = lineas[b]
            if (origen >= renglones || n == 0) break
            val copiar = minOf(n * ANCHO, armada.size - destino, datos.size - origen * ANCHO)
            if (copiar > 0) datos.copyInto(armada, destino, origen * ANCHO, origen * ANCHO + copiar)
            if ((banderas[b] and 0x01) == 0) origen += n
            destino += n * ANCHO
        }
        // libfprint marca la imagen como «colores invertidos» y la normaliza volteándola en los dos ejes.
        val fin = ByteArray(ALTO * ANCHO)
        for (y in 0 until ALTO) for (x in 0 until ANCHO)
            fin[(ALTO - 1 - y) * ANCHO + (ANCHO - 1 - x)] = (255 - (armada[y * ANCHO + x].toInt() and 0xff)).toByte()
        return fin
    }

    private fun pedirLlave(numero: Int): Int {
        val semilla = azar.nextInt()
        usb.escribirRegistros(REG_SEMILLA, ByteBuffer.allocate(5).order(LITTLE_ENDIAN).put(numero.toByte()).putInt(semilla).array())
        return ByteBuffer.wrap(usb.leerRegistros(REG_LLAVE, 4)).order(LITTLE_ENDIAN).int xor semilla
    }

    private fun esperarInterrupcion(tipo: Int, ms: Int): Boolean {
        val limite = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < limite) {
            val irq = usb.leerInterrupcion((limite - System.currentTimeMillis()).coerceIn(1L, 1_000L).toInt())
            if (irq == null || irq.size < 2) continue
            val t = ((irq[0].toInt() and 0xff) shl 8) or (irq[1].toInt() and 0xff)
            log("interrupción ${"%04x".format(t)}")
            if (t == tipo) return true
            if (t == IRQ_MUERTE) log("aviso: interrupción 0800 (el lector anuncia que la siguiente captura puede fallar)")
        }
        return false
    }

    private fun leer1(reg: Int) = usb.leerRegistros(reg, 1)[0].toInt() and 0xff

    private fun escribir1(reg: Int, valor: Int) = usb.escribirRegistros(reg, byteArrayOf(valor.toByte()))

    /** No se puso el dedo en el tiempo pedido. */
    class TiempoAgotado : Exception()

    companion object {
        const val ANCHO = 384
        const val ALTO = 290
        private const val REG_HWSTAT = 0x07
        private const val REG_SEMILLA = 0x33
        private const val REG_LLAVE = 0x34
        private const val REG_MODO = 0x4e
        private const val REG_INFO = 0xf0
        private const val MODO_ESPERA_DEDO = 0x10
        private const val MODO_ESPERA_RETIRO = 0x12
        private const val MODO_CAPTURA = 0x20
        private const val MODO_APAGADO = 0x70
        private const val IRQ_ENCENDIDO = 0x56aa
        private const val IRQ_DEDO_PUESTO = 0x0101
        private const val IRQ_DEDO_RETIRADO = 0x0200
        private const val IRQ_MUERTE = 0x0800
        private const val CABECERA = 64

        private fun siguienteLlave(llave: Int): Int {
            var bit = llave and 0x9248144d.toInt()
            bit = bit xor (bit shl 16)
            bit = bit xor (bit shl 8)
            bit = bit xor (bit shl 4)
            bit = bit xor (bit shl 2)
            bit = bit xor (bit shl 1)
            return (bit and Int.MIN_VALUE) or (llave ushr 1)
        }

        private fun descifrarBloque(d: ByteArray, inicio: Int, cuantos: Int, llaveInicial: Int): Int {
            var llave = llaveInicial
            var i = inicio
            while (i < inicio + cuantos - 1) {
                val x = ((llave ushr 4) and 1) or (((llave ushr 8) and 1) shl 1) or (((llave ushr 11) and 1) shl 2) or
                    (((llave ushr 14) and 1) shl 3) or (((llave ushr 18) and 1) shl 4) or (((llave ushr 21) and 1) shl 5) or
                    (((llave ushr 24) and 1) shl 6) or (((llave ushr 29) and 1) shl 7)
                llave = siguienteLlave(llave)
                d[i] = (d[i + 1].toInt() xor x).toByte()
                i++
            }
            d[i] = 0 // el último byte es cero por definición
            return siguienteLlave(llave)
        }

        private fun hex(v: Int) = "%02x".format(v)
    }
}

internal fun hexs(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
