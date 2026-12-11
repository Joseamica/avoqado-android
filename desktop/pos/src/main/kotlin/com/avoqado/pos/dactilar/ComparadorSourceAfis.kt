package com.avoqado.pos.dactilar

import com.machinezoo.sourceafis.FingerprintImage
import com.machinezoo.sourceafis.FingerprintImageOptions
import com.machinezoo.sourceafis.FingerprintMatcher
import com.machinezoo.sourceafis.FingerprintTemplate
import java.util.Collections
import java.util.WeakHashMap

/**
 * SourceAFIS 3.18.1 ([ParametrosDactilares.FORMATO]): la plantilla es su CBOR y el puntaje, su `match` (hz:45c542ef:D1).
 * Recibe píxeles en gris del lector: nunca decodifica archivos de imagen (en ANDROID eso truena).
 *
 * Un `FingerprintMatcher` por sonda, y cada plantilla de la lista se lee (deserializa) una sola vez (revisión final I2).
 */
class ComparadorSourceAfis : ComparadorDeHuellas {
    /**
     * Las plantillas ya leídas, por el MISMO arreglo (identidad) que guarda la lista en memoria: el siguiente dedo no las vuelve a leer.
     * Llaves débiles: al vaciar el almacén la lista suelta sus arreglos y sus entradas se van con ellos; una lista nueva trae arreglos
     * nuevos y nunca encuentra una de antes.
     */
    private val leidas: MutableMap<ByteArray, FingerprintTemplate> = Collections.synchronizedMap(WeakHashMap())

    override fun plantilla(img: ImagenDeHuella): ByteArray {
        val opciones = FingerprintImageOptions().dpi(ParametrosDactilares.DPI.toDouble())
        return FingerprintTemplate(FingerprintImage(img.ancho, img.alto, img.pixeles, opciones)).toByteArray()
    }

    override fun contra(sonda: ByteArray): (ByteArray) -> Double {
        val matcher = FingerprintMatcher(FingerprintTemplate(sonda))
        return { candidata -> matcher.match(leidas.getOrPut(candidata) { FingerprintTemplate(candidata) }) }
    }
}
