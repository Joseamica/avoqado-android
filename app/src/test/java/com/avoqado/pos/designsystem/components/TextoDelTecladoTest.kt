package com.avoqado.pos.designsystem.components

import com.avoqado.pos.core.data.network.OverrideResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * hz:a3cf9914:D28 (r3 #9): si el código es de alguien que no tiene el permiso, el teclado del encargado dice QUÉ no autoriza, con la
 * acción del permiso (nunca con la etiqueta del teclado: en el retiro es «Retiro de $… · concepto»). Los demás rechazos, como hoy.
 */
class TextoDelTecladoTest {

    @Test
    fun `sin el permiso dice que accion no autoriza ese codigo`() {
        assertEquals("Ese PIN no autoriza «dar de alta un cliente»", textoDelRechazo(OverrideResult.Insufficient, "customers:create"))
        assertEquals(
            "Ese PIN no autoriza «retirar efectivo de la caja»",
            textoDelRechazo(OverrideResult.Insufficient, "cash-drawer:pay-out"),
        )
        assertEquals("Ese PIN no autoriza «editar a alguien del equipo»", textoDelRechazo(OverrideResult.Insufficient, "teams:update"))
    }

    @Test
    fun `los demas rechazos dicen lo de hoy y autorizado no dice nada`() {
        assertEquals("PIN incorrecto", textoDelRechazo(OverrideResult.WrongPin, "customers:create"))
        assertEquals("Demasiados intentos. Espera 15 minutos.", textoDelRechazo(OverrideResult.TooManyAttempts, "customers:create"))
        assertEquals(
            "Necesitas conexión para pedir autorización",
            textoDelRechazo(OverrideResult.Failed("Necesitas conexión para pedir autorización"), "customers:create"),
        )
        assertNull(textoDelRechazo(OverrideResult.Granted(token = "t", authorizedByName = "Encargado"), "customers:create"))
    }

    /** hz:nube0000:nb1b7f75: de fábrica el gerente no trae estos dos; decirle «pide a un gerente» mandaba con quien no puede. */
    @Test
    fun `lo que un gerente no trae de fabrica se le pide a alguien con permiso`() {
        assertEquals("Pide a un gerente su PIN.", aQuienPedirElPin("cash-drawer:pay-out"))
        assertEquals("Pide a un gerente su PIN.", aQuienPedirElPin("un:permiso-nuevo"))
        assertEquals("Pide su PIN a alguien con permiso.", aQuienPedirElPin("tpv-terminal:settings"))
        assertEquals("Pide su PIN a alguien con permiso.", aQuienPedirElPin("giftCards:enable"))
        assertEquals("Pide su PIN a alguien con permiso.", aQuienPedirElPin("cash-drawer:open-no-sale"))   // también la trae el cajero
    }
}
