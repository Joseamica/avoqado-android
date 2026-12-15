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

    /** hz:f28a005c:D7: la Sunmi D3 no tiene cámara; con el ajuste prendido de fábrica pedía el permiso y dejaba el fondo en negro. */
    @Test fun `sin camara en el aparato abre listo para la pistola aunque el ajuste este prendido`() {
        assertEquals(ArranqueDelEscaner.MANUAL, arranqueDelEscaner(lectorIntegrado = false, escanerConCamara = true, hayCamara = false))
        assertEquals(ArranqueDelEscaner.LECTOR_INTEGRADO, arranqueDelEscaner(lectorIntegrado = true, escanerConCamara = true, hayCamara = false))
    }
}
