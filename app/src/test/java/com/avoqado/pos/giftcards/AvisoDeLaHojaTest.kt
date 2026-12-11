package com.avoqado.pos.giftcards

import com.avoqado.pos.giftcards.data.DesenlaceDeCobro
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.giftcards.presentation.avisoDeLaHoja
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AvisoDeLaHojaTest {
    @Test fun `sin red no repite lo que ya dice el encabezado`() {
        val sinRed = DesenlaceDeCobro.NoSalio(TextosDeTarjetas.SIN_RED)
        assertNull(avisoDeLaHoja(sinRed, sinRed = true))
        assertEquals(TextosDeTarjetas.SIN_RED, avisoDeLaHoja(sinRed, sinRed = false))
        assertEquals("Otro motivo", avisoDeLaHoja(DesenlaceDeCobro.NoSalio("Otro motivo"), sinRed = true))
    }
}
