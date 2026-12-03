package com.avoqado.lector4500

import com.avoqado.lector4500.Lector4500.Companion.ALTO
import com.avoqado.lector4500.Lector4500.Companion.ANCHO
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Lector4500GrabadoTest {
    private fun recurso(nombre: String) = javaClass.getResourceAsStream("/grabacion/$nombre")!!.use { it.readBytes() }

    @Test
    fun `la grabación de libfprint da la imagen esperada`() {
        val transporte = TransporteGrabado(recurso("capture.pcapng"))
        val lector = Lector4500(transporte)
        val imagen = lector.apply { arrancar() }.capturar(5)
        lector.apagar()

        val esperada = ImageIO.read(recurso("capture.png").inputStream())
        val iguales = (0 until ANCHO * ALTO).count { (esperada.getRGB(it % ANCHO, it / ANCHO) and 0xff) == (imagen[it].toInt() and 0xff) }
        assertEquals(111_360, iguales)
        assertTrue(transporte.diferencias().isEmpty(), transporte.diferencias().joinToString("\n"))
    }
}
