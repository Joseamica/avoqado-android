package com.avoqado.pos.dactilar

import com.avoqado.pos.dactilar.FormaDeLaHuella.EN_PAUSA
import com.avoqado.pos.dactilar.FormaDeLaHuella.LEYENDO
import com.avoqado.pos.dactilar.FormaDeLaHuella.NO_RECONOCIDA
import com.avoqado.pos.dactilar.FormaDeLaHuella.QUIETA
import com.avoqado.pos.dactilar.FormaDeLaHuella.RECONOCIDA
import org.junit.Assert.assertEquals
import org.junit.Test

/** Lo que enseña la huella arriba del teclado de PIN (sesión del dedo, 9-dic, T4; hz:45c542ef:D1). */
class VistaDelDedoTest {
    private val ana = HuellaDeLaSucursal("sv-1", "st-1", "Ana López", "CASHIER", "rev-1", ParametrosDactilares.FORMATO, emptyList())

    @Test fun `quieta con el texto de hoy`() {
        val v = VistaDelDedo()
        assertEquals(QUIETA, v.forma)
        assertEquals("Pon tu dedo o escribe tu PIN", v.texto)
        assertEquals(0, v.sacudidas)
    }

    @Test fun `leyendo llena la huella sin cambiar el texto y al terminar sin desenlace vuelve a quieta`() {
        val leyendo = VistaDelDedo().leyendo(true)
        assertEquals(LEYENDO, leyendo.forma)
        assertEquals(AvisoDelDedo.PON_TU_DEDO.texto, leyendo.texto)
        assertEquals(QUIETA, leyendo.leyendo(false).forma)
    }

    @Test fun `reconocida con su PIN en la caja dice Hola con su nombre de pila mientras el SERVIDOR contesta`() {
        val v = VistaDelDedo().leyendo(true).conDedo(DelDedo.MandarPin("1234", ana)).leyendo(false)
        assertEquals(RECONOCIDA, v.forma)
        assertEquals("Hola, Ana", v.texto)
    }

    @Test fun `la primera vez y el PIN cambiado conservan sus textos`() {
        assertEquals(
            "Hola, Ana. Primera vez con tu huella en esta caja: escribe tu PIN",
            VistaDelDedo().conDedo(DelDedo.PrimeraVez(ana, 0)).texto,
        )
        assertEquals("Hola, Ana. Tu PIN cambió: escríbelo una vez", VistaDelDedo().conDedo(DelDedo.PrimeraVez(ana, 0, pinCambio = true)).texto)
        assertEquals(RECONOCIDA, VistaDelDedo().conDedo(DelDedo.PrimeraVez(ana, 0)).forma)
    }

    @Test fun `si el SERVIDOR rechaza el PIN que mando el dedo, la palomita se va`() {
        val v = VistaDelDedo().conDedo(DelDedo.MandarPin("1234", ana)).conError()
        assertEquals(QUIETA, v.forma)
        assertEquals(AvisoDelDedo.PON_TU_DEDO.texto, v.texto)
    }

    @Test fun `un error con la primera vez deja el Hola que pide teclear`() {
        val primera = VistaDelDedo().conDedo(DelDedo.PrimeraVez(ana, 0))
        assertEquals(primera, primera.conError())
        assertEquals(VistaDelDedo(), VistaDelDedo().conError())
    }

    @Test fun `no reconocida tiembla cada vez`() {
        val una = VistaDelDedo().leyendo(true).conAviso(AvisoDelDedo.NO_TE_RECONOCI)
        assertEquals(NO_RECONOCIDA, una.forma)
        assertEquals(1, una.sacudidas)
        assertEquals(AvisoDelDedo.NO_TE_RECONOCI.texto, una.texto)
        val dos = una.leyendo(true).conAviso(AvisoDelDedo.NO_TE_RECONOCI)
        assertEquals(2, dos.sacudidas)
        assertEquals("terminar de leer no le quita el rojo", NO_RECONOCIDA, dos.leyendo(false).forma)
    }

    @Test fun `en pausa gris con su causa, y al terminar vuelve a quieta`() {
        val fallos = VistaDelDedo().conAviso(AvisoDelDedo.PAUSA_POR_FALLOS)
        assertEquals(EN_PAUSA, fallos.forma)
        assertEquals(AvisoDelDedo.PAUSA_POR_FALLOS.texto, fallos.texto)
        assertEquals(EN_PAUSA, VistaDelDedo().conAviso(AvisoDelDedo.PAUSA_POR_EMPATE).forma)
        assertEquals(0, fallos.sacudidas)
        assertEquals(VistaDelDedo(), fallos.conAviso(AvisoDelDedo.PON_TU_DEDO))
    }

    // W5' (hz:45c542ef:D1, Codex windows arreglos r2 #9): el dibujo nunca se queda «leyendo».

    @Test fun `mientras se manda un PIN, una lectura nueva no llena la huella pero el fin de una lectura si la regresa a quieta`() {
        val leyendo = VistaDelDedo().leyendo(true)
        assertEquals(LEYENDO, leyendo.leyendo(true, ocupado = true).forma)
        assertEquals("la lectura terminó durante el envío", QUIETA, leyendo.leyendo(false, ocupado = true).forma)
        assertEquals(VistaDelDedo(), VistaDelDedo().leyendo(true, ocupado = true))
        val hola = VistaDelDedo().conDedo(DelDedo.MandarPin("1234", ana))
        assertEquals("el «Hola» del envío en curso se queda", hola, hola.leyendo(false, ocupado = true))
    }

    @Test fun `un PIN rechazado regresa a quieta una huella que se quedo leyendo`() {
        assertEquals(QUIETA, VistaDelDedo().leyendo(true).conError().forma)
    }
}
