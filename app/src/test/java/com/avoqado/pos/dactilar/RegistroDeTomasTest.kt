package com.avoqado.pos.dactilar

import com.avoqado.pos.dactilar.RegistroDeTomas.Paso
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Registrar un dedo: se juntan [ParametrosDactilares.TOMAS] tomas parecidas entre sí, con tope de toques (hz:45c542ef:D1). */
class RegistroDeTomasTest {

    /** Cada plantilla es un byte (su nombre); el puntaje sale de la tabla y es 80 si no está en ella. */
    private class ComparadorDeTabla(private val tabla: Map<Set<Byte>, Double>) : ComparadorDeHuellas {
        override fun plantilla(img: ImagenDeHuella): ByteArray = error("no se usa")
        override fun contra(sonda: ByteArray): (ByteArray) -> Double = { b -> tabla[setOf(sonda[0], b[0])] ?: 80.0 }
    }

    private fun toma(nombre: Int) = byteArrayOf(nombre.toByte())

    private fun nombres(paso: Paso): List<Int> = (paso as Paso.Lista).plantillas.map { it[0].toInt() }

    @Test fun `6 tomas parecidas dan Lista`() {
        val registro = RegistroDeTomas(ComparadorDeTabla(emptyMap()))

        val pasos = (1..6).map { registro.agregar(toma(it)) }

        assertEquals((1..5).map { Paso.Otra(it) }, pasos.take(5))
        assertEquals((1..6).toList(), nombres(pasos.last()))
    }

    @Test fun `una distinta no entra`() {
        // La 3 se parece a la 1 pero no a la 2: tiene que parecerse a TODAS las aceptadas.
        val registro = RegistroDeTomas(ComparadorDeTabla(mapOf(setOf<Byte>(2, 3) to 10.0)))

        assertEquals(Paso.Otra(1), registro.agregar(toma(1)))
        assertEquals(Paso.Otra(2), registro.agregar(toma(2)))
        assertEquals(Paso.NoCoincide, registro.agregar(toma(3)))
        assertEquals(Paso.Otra(3), registro.agregar(toma(4)))
        assertEquals(Paso.Otra(4), registro.agregar(toma(5)))
        assertEquals(Paso.Otra(5), registro.agregar(toma(6)))

        assertEquals(listOf(1, 2, 4, 5, 6, 7), nombres(registro.agregar(toma(7))))
    }

    @Test fun `12 toques sin juntar 6 da SinSuerte`() {
        // Sólo la 1 entra: ninguna otra se le parece.
        val tabla = (2..12).associate { setOf<Byte>(1, it.toByte()) to 5.0 }
        val registro = RegistroDeTomas(ComparadorDeTabla(tabla))

        val pasos = (1..12).map { registro.agregar(toma(it)) }

        assertEquals(Paso.Otra(1), pasos.first())
        assertTrue(pasos.subList(1, 11).all { it == Paso.NoCoincide })
        assertEquals(Paso.SinSuerte, pasos.last())
    }
}
