package com.avoqado.pos.dactilar

import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** SourceAFIS con la grabación pública de libfprint (un 4500 real, 384×290 a 512 dpi), no con huellas de un cliente. */
class ComparadorSourceAfisTest {
    private val comparador = ComparadorSourceAfis()

    private val imagen: ImagenDeHuella = javaClass.getResourceAsStream("/grabacion/capture.png")!!.use { ImageIO.read(it) }.let { png ->
        ImagenDeHuella(ByteArray(png.width * png.height) { (png.getRGB(it % png.width, it / png.width) and 0xff).toByte() }, png.width, png.height)
    }

    @Test fun `la misma huella pasa el umbral de identificar`() {
        val puntaje = comparador.contra(comparador.plantilla(imagen))(comparador.plantilla(imagen))

        println("puntaje de la huella contra sí misma: $puntaje")
        assertTrue(puntaje >= ParametrosDactilares.UMBRAL_IDENTIFICAR, "puntaje $puntaje")
    }

    @Test fun `la misma huella en espejo no pasa el umbral entre tomas`() {
        // SourceAFIS tolera giros pero no espejos: el espejo es otra huella con la misma calidad de imagen.
        val puntaje = comparador.contra(comparador.plantilla(imagen))(comparador.plantilla(espejo))

        println("puntaje de la huella contra su espejo: $puntaje")
        assertTrue(puntaje < ParametrosDactilares.UMBRAL_ENTRE_TOMAS, "puntaje $puntaje")
    }

    /** La misma huella en espejo: otra huella con la misma calidad de imagen. */
    private val espejo: ImagenDeHuella get() {
        val (ancho, alto) = imagen.ancho to imagen.alto
        return ImagenDeHuella(ByteArray(ancho * alto) { imagen.pixeles[(it / ancho) * ancho + (ancho - 1 - it % ancho)] }, ancho, alto)
    }

    private class AlmacenDeLaPrueba : AlmacenDactilar {
        val datos = ConcurrentHashMap<String, String>()
        override fun leer(llave: String): String? = datos[llave]
        override fun escribir(llave: String, valor: String?): Boolean {
            if (valor == null) datos.remove(llave) else datos[llave] = valor
            return true
        }
        override fun epoca(): Long = 0
        override fun vaciar() = Unit
    }

    @Test fun `identificar entre 500 personas con 6 plantillas cada una (registra cuánto tarda)`() {
        // Revisión final I2: un dedo contra la lista de una sucursal grande. Se registra, no se exige: la PC de la caja es otra.
        val (real, otra) = comparador.plantilla(imagen) to comparador.plantilla(espejo)
        val b64 = Base64.getEncoder()
        val lista = List(500) { i ->
            HuellaDeLaSucursal(
                "sv-$i", "st-$i", "Persona $i", "CASHIER", "rev-$i", ParametrosDactilares.FORMATO,
                List(ParametrosDactilares.TOMAS) { b64.encodeToString(if (i == 250) real else otra) },
            )
        }
        val almacen = AlmacenDeLaPrueba()
        val huellas = HuellasDeLaSucursal(almacen, comparador, CajitaDePines(almacen))
        check(huellas.reemplazar("v1", 1, lista, lista.size, almacen.epoca()))

        var primera: Identificacion? = null
        var siguiente: Identificacion? = null
        val msPrimera = measureTimeMillis { primera = huellas.identificar("v1", real) }
        val msSiguiente = measureTimeMillis { siguiente = huellas.identificar("v1", real) }

        println("identificar entre 500 personas (3,000 plantillas): el primer dedo $msPrimera ms, el siguiente $msSiguiente ms")
        assertEquals("sv-250", assertIs<Identificacion.Persona>(primera).huella.staffVenueId)
        assertEquals("sv-250", assertIs<Identificacion.Persona>(siguiente).huella.staffVenueId)
    }
}
