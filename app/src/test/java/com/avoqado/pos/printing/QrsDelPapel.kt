package com.avoqado.pos.printing

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** Una imagen `GS v 0` del papel: dónde empieza su comando, dónde acaban sus puntos y los puntos. */
class ImagenDelPapel(val inicio: Int, val fin: Int, val anchoPuntos: Int, val alto: Int, val bits: ByteArray)

/** Las imágenes `GS v 0` del papel, en orden; los puntos de una imagen no se leen como comandos. */
fun imagenesDelPapel(bytes: ByteArray): List<ImagenDelPapel> {
    val out = mutableListOf<ImagenDelPapel>()
    var i = 0
    while (i + 8 <= bytes.size) {
        if (bytes[i] == 0x1D.toByte() && bytes[i + 1] == 0x76.toByte() && bytes[i + 2] == 0x30.toByte()) {
            val anchoBytes = (bytes[i + 4].toInt() and 0xFF) + 256 * (bytes[i + 5].toInt() and 0xFF)
            val alto = (bytes[i + 6].toInt() and 0xFF) + 256 * (bytes[i + 7].toInt() and 0xFF)
            val fin = i + 8 + anchoBytes * alto
            out += ImagenDelPapel(i, fin, anchoBytes * 8, alto, bytes.copyOfRange(i + 8, fin))
            i = fin
        } else {
            i++
        }
    }
    return out
}

/**
 * El papel sin los puntos de sus imágenes: para buscar comandos y texto sin topar con un azar de los puntos. Cada imagen
 * queda como su comando `GS v 0` de 0 renglones, así que lo que queda se sigue leyendo como ESC/POS.
 */
fun sinImagenes(bytes: ByteArray): ByteArray {
    var resto = bytes
    for (img in imagenesDelPapel(bytes).reversed()) {
        val cabeza = resto.copyOfRange(img.inicio, img.inicio + 8).also { it[6] = 0; it[7] = 0 }
        resto = resto.copyOfRange(0, img.inicio) + cabeza + resto.copyOfRange(img.fin, resto.size)
    }
    return resto
}

/** Lo que lee un teléfono en cada QR impreso como imagen (las que no son QR, como el logo, no cuentan). */
/** [arribaYAbajo]: blanco que se agrega arriba y abajo al leer; 0 = como si hubiera texto pegado (la imagen trae su zona muda). */
fun qrsDelPapel(bytes: ByteArray, arribaYAbajo: Int = 40): List<String> = imagenesDelPapel(bytes).mapNotNull { leerQr(it, arribaYAbajo) }

fun leerQr(img: ImagenDelPapel, arribaYAbajo: Int = 40): String? {
    // Margen blanco a los lados: en el papel lo dan el centrado. Arriba y abajo, [arribaYAbajo].
    val margen = 40
    val w = img.anchoPuntos + 2 * margen
    val h = img.alto + 2 * arribaYAbajo
    val anchoBytes = img.anchoPuntos / 8
    val pixeles = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    for (y in 0 until img.alto) for (x in 0 until img.anchoPuntos) {
        val negro = (img.bits[y * anchoBytes + x / 8].toInt() shr (7 - x % 8)) and 1 == 1
        if (negro) pixeles[(y + arribaYAbajo) * w + x + margen] = 0xFF000000.toInt()
    }
    return try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, h, pixeles)))).text
    } catch (_: ReaderException) {
        null
    }
}
