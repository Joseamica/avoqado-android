package com.avoqado.pos.designsystem.components

import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.PlanTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlanGateTest {

    @Test fun `el estilo sale del tier y no del nombre del plan`() {
        assertEquals(EstiloDeCandado.PREMIUM, estiloDelCandado(PlanTier.PREMIUM, "Plus"))
        assertEquals(EstiloDeCandado.PRO, estiloDelCandado(PlanTier.PRO, "Premium total"))
        assertEquals(EstiloDeCandado.PRO, estiloDelCandado(PlanTier.FREE, "Gratis"))
    }

    @Test fun `sin tier se adivina por el texto como antes`() {
        assertEquals(EstiloDeCandado.PREMIUM, estiloDelCandado(null, "Premium"))
        assertEquals(EstiloDeCandado.PRO, estiloDelCandado(null, "Pro"))
    }

    @Test fun `ningun plan tiene su propio estilo y no manda a mejorar el plan`() {
        assertEquals(EstiloDeCandado.NINGUNO, estiloDelCandado(null, PlanManager.NINGUN_PLAN))
        val texto = textoDelCandado(PlanManager.NINGUN_PLAN)
        assertFalse(texto.contains("Actívala"))
        assertFalse(texto.contains("parte del plan"))
    }

    @Test fun `el cuerpo del candado nombra el plan del servidor`() {
        assertEquals(
            "Esta función es parte del plan Plus. Actívala desde tu dashboard web (Configuración → Plan).",
            textoDelCandado("Plus"),
        )
    }
}
