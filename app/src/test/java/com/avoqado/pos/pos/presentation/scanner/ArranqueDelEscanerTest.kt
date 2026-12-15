package com.avoqado.pos.pos.presentation.scanner

import org.junit.Assert.assertEquals
import org.junit.Test

/** Ajustes › Escáner con la cámara: el lector integrado manda como hoy; apagado, abre sin cámara (pistola o teclado). */
class ArranqueDelEscanerTest {
    @Test fun `con lector integrado abre con el lector, este como este el ajuste`() {
        assertEquals(ArranqueDelEscaner.LECTOR_INTEGRADO, arranqueDelEscaner(lectorIntegrado = true, escanerConCamara = true))
        assertEquals(ArranqueDelEscaner.LECTOR_INTEGRADO, arranqueDelEscaner(lectorIntegrado = true, escanerConCamara = false))
    }

    @Test fun `sin lector integrado - prendido abre la camara, apagado sin camara`() {
        assertEquals(ArranqueDelEscaner.CAMARA, arranqueDelEscaner(lectorIntegrado = false, escanerConCamara = true))
        assertEquals(ArranqueDelEscaner.MANUAL, arranqueDelEscaner(lectorIntegrado = false, escanerConCamara = false))
    }
}
