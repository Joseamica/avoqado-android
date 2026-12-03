package com.avoqado.pos.dactilar

import com.machinezoo.sourceafis.FingerprintImage
import com.machinezoo.sourceafis.FingerprintImageOptions
import com.machinezoo.sourceafis.FingerprintMatcher
import com.machinezoo.sourceafis.FingerprintTemplate

/**
 * SourceAFIS 3.18.1 ([ParametrosDactilares.FORMATO]): la plantilla es su CBOR y el puntaje, su `match` (hz:45c542ef:D1).
 * Recibe píxeles en gris del lector: nunca decodifica archivos de imagen (en ANDROID eso truena).
 */
class ComparadorSourceAfis : ComparadorDeHuellas {
    override fun plantilla(img: ImagenDeHuella): ByteArray {
        val opciones = FingerprintImageOptions().dpi(ParametrosDactilares.DPI.toDouble())
        return FingerprintTemplate(FingerprintImage(img.ancho, img.alto, img.pixeles, opciones)).toByteArray()
    }

    override fun puntaje(a: ByteArray, b: ByteArray): Double = FingerprintMatcher(FingerprintTemplate(a)).match(FingerprintTemplate(b))
}
