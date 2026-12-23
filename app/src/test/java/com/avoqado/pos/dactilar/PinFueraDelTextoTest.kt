package com.avoqado.pos.dactilar

import com.avoqado.pos.auth.data.model.AprenderPinRequest
import com.avoqado.pos.auth.data.model.ScreenUnlockRequest
import com.avoqado.pos.auth.data.model.SwitchUserRequest
import com.avoqado.pos.core.data.network.OverrideRequestBody
import com.avoqado.pos.timeclock.data.model.StaffIdentifyRequest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Las peticiones que llevan un PIN nunca lo enseñan en su texto (Codex windows r1 #11, hz:45c542ef:D1): con el dedo, el PIN sale de la
 * cajita sin que nadie lo teclee, y un `toString` que lo trae lo dejaría en cualquier log que imprima la petición.
 */
class PinFueraDelTextoTest {
    private val pin = "907531"

    private fun sinPin(peticion: Any) {
        val texto = peticion.toString()
        assertFalse("$texto trae el PIN", texto.contains(pin))
        assertTrue("$texto dice qué clase es", texto.startsWith(peticion.javaClass.simpleName))
    }

    @Test fun `la autorización del gerente`() = sinPin(OverrideRequestBody(pin, "cash-drawer:pay-out", "llave-1", "sv-1", "rev-1"))

    @Test fun `cambiar usuario`() = sinPin(SwitchUserRequest(pin, "sv-1", "rev-1"))

    @Test fun `destapar el candado`() = sinPin(ScreenUnlockRequest(pin, puedeRelevo = true, paraStaffVenueId = "sv-1", huellaRevision = "rev-1"))

    @Test fun `aprender el PIN del candado`() = sinPin(AprenderPinRequest(pin))

    @Test fun `el checador`() = sinPin(StaffIdentifyRequest(pin, "sv-1", "rev-1"))

    @Test fun `empezar el alta`() = sinPin(EmpezarAltaBody("sv-1", pin, "2026-12-04", "a".repeat(64)))
}
