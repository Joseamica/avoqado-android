package com.avoqado.pos.dactilar

import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/** SourceAFIS con la grabación pública de libfprint (un 4500 real, 384×290 a 512 dpi), no con huellas de un cliente. */
class ComparadorSourceAfisTest {
    private val comparador = ComparadorSourceAfis()

    private val imagen: ImagenDeHuella = javaClass.getResourceAsStream("/grabacion/capture.png")!!.use { ImageIO.read(it) }.let { png ->
        ImagenDeHuella(ByteArray(png.width * png.height) { (png.getRGB(it % png.width, it / png.width) and 0xff).toByte() }, png.width, png.height)
    }

    @Test fun `la misma huella pasa el umbral de identificar`() {
        val puntaje = comparador.puntaje(comparador.plantilla(imagen), comparador.plantilla(imagen))

        println("puntaje de la huella contra sí misma: $puntaje")
        assertTrue(puntaje >= ParametrosDactilares.UMBRAL_IDENTIFICAR, "puntaje $puntaje")
    }

    @Test fun `la misma huella en espejo no pasa el umbral entre tomas`() {
        // SourceAFIS tolera giros pero no espejos: el espejo es otra huella con la misma calidad de imagen.
        val (ancho, alto) = imagen.ancho to imagen.alto
        val espejo = ImagenDeHuella(ByteArray(ancho * alto) { imagen.pixeles[(it / ancho) * ancho + (ancho - 1 - it % ancho)] }, ancho, alto)

        val puntaje = comparador.puntaje(comparador.plantilla(imagen), comparador.plantilla(espejo))

        println("puntaje de la huella contra su espejo: $puntaje")
        assertTrue(puntaje < ParametrosDactilares.UMBRAL_ENTRE_TOMAS, "puntaje $puntaje")
    }
}
