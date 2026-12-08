package com.avoqado.pos.timeclock.presentation

import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DedoDePrueba
import com.avoqado.pos.timeclock.data.ErrorDelServidor
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.timeclock.data.model.StaffData
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * El dedo en el reloj checador (hz:45c542ef:D1): quien se identifica con el dedo checa con el PIN de la cajita y su huella en cada
 * paso; si el SERVIDOR dice que ese PIN ya no es suyo (`HUELLA_PIN_VIEJO`), en el paso que sea, la hoja vuelve al teclado y nunca
 * reintenta con el PIN anterior.
 */
class EstadoDelChecadorTest {
    private val dedo = DedoDePrueba("v1")
    private val repo = mockk<TimeEntryRepository>()
    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val checador = EstadoDelChecador(repo, "v1", dedo.dedoAPin, alcance)
    private val suMensaje = "No pude usar tu huella: escribe tu PIN"

    private fun persona(id: String, conFoto: Boolean = false) = StaffData(id = id, name = "Persona", requireClockInPhoto = conFoto)
    private fun <T> pinViejo(): Result<T> = Result.failure(ErrorDelServidor(suMensaje, DedoAPin.HUELLA_PIN_VIEJO))

    @After fun soltar() {
        dedo.soltarLaLista()
        alcance.cancel()
    }

    @Test fun `PrimeraVez con el PIN de otra persona entra esa persona y no guarda`() = runTest {
        coEvery { repo.identifyStaff("5555", null) } returns Result.success(persona("st-otra"))

        checador.recordar(dedo.primeraVez())
        checador.identificar("5555", checador.primeraVez)

        assertEquals(TimeClockScreen.IDENTIFIED, checador.pantalla)
        assertEquals("st-otra", checador.staffData?.id)
        coVerify { repo.identifyStaff("5555", null) }   // lo tecleado va sin huella: entra quien diga el PIN
        assertNull(dedo.guardado())
    }

    @Test fun `PrimeraVez con su PIN guarda`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(persona("st-1"))
        coEvery { repo.clockIn("2468", null, null) } returns Result.success(Unit)

        checador.recordar(dedo.primeraVez())
        checador.identificar("2468", checador.primeraVez)
        checador.conSuPin { pin, huella -> repo.clockIn(pin, null, huella) }

        assertEquals("2468", dedo.guardado())
        coVerify { repo.clockIn("2468", null, null) }   // la entrada, con lo tecleado y sin huella
    }

    @Test fun `MandarPin manda la huella en la entrada, la salida y los descansos`() = runTest {
        val mandar = dedo.conPinGuardado("4321")
        coEvery { repo.identifyStaff("4321", dedo.suHuella) } returns Result.success(persona("st-1"))
        coEvery { repo.clockIn(any(), any(), any()) } returns Result.success(Unit)
        coEvery { repo.startBreak(any(), any(), any()) } returns Result.success(Unit)
        coEvery { repo.endBreak(any(), any(), any()) } returns Result.success(Unit)
        coEvery { repo.clockOut(any(), any(), any()) } returns Result.success(Unit)

        checador.identificar(mandar.pin, mandar)
        checador.conSuPin { pin, huella -> repo.clockIn(pin, "nota", huella) }
        checador.conSuPin { pin, huella -> repo.startBreak(pin, "meal", huella) }
        checador.conSuPin { pin, huella -> repo.endBreak(pin, null, huella) }
        checador.conSuPin { pin, huella -> repo.clockOut(pin, null, huella) }

        coVerify { repo.clockIn("4321", "nota", dedo.suHuella) }
        coVerify { repo.startBreak("4321", "meal", dedo.suHuella) }
        coVerify { repo.endBreak("4321", null, dedo.suHuella) }
        coVerify { repo.clockOut("4321", null, dedo.suHuella) }
        assertEquals("", checador.pin)   // el PIN de la cajita nunca se pinta en el teclado
    }

    @Test fun `MandarPin con HUELLA_PIN_VIEJO quita de la cajita y avisa`() = runTest {
        val mandar = dedo.conPinGuardado("4321")
        coEvery { repo.identifyStaff("4321", dedo.suHuella) } returns pinViejo()

        checador.identificar(mandar.pin, mandar)

        assertEquals(TimeClockScreen.PIN_ENTRY, checador.pantalla)
        assertEquals(suMensaje, checador.error)
        dedo.esperarQueSeQuite()
        coVerify(timeout = 5_000) { dedo.sinc.pedirAhora("v1", true) }
    }

    @Test fun `HUELLA_PIN_VIEJO en Foto de entrada regresa al teclado y el reintento no manda el PIN viejo`() = runTest {
        val mandar = dedo.conPinGuardado("4321")
        val foto = byteArrayOf(1, 2, 3)
        coEvery { repo.identifyStaff("4321", dedo.suHuella) } returns Result.success(persona("st-1", conFoto = true))
        coEvery { repo.clockInConSelfie("4321", null, foto, dedo.suHuella) } returns pinViejo()
        coEvery { repo.identifyStaff("1111", null) } returns Result.success(persona("st-1", conFoto = true))
        coEvery { repo.clockInConSelfie("1111", null, foto, null) } returns Result.success(true)

        checador.identificar(mandar.pin, mandar)
        checador.pantalla = TimeClockScreen.SELFIE   // «Entrada» con la foto que pide el negocio
        checador.conSuPin { pin, huella -> repo.clockInConSelfie(pin, null, foto, huella) }

        assertEquals("De vuelta al teclado", TimeClockScreen.PIN_ENTRY, checador.pantalla)
        assertEquals(suMensaje, checador.error)
        assertNull("Ya no hay a quién checar sin identificarse otra vez", checador.staffData)
        dedo.esperarQueSeQuite()

        // Teclea su PIN y vuelve a tomar la foto: nada viaja con el PIN de la cajita.
        checador.identificar("1111", checador.primeraVez)
        checador.pantalla = TimeClockScreen.SELFIE
        checador.conSuPin { pin, huella -> repo.clockInConSelfie(pin, null, foto, huella) }

        coVerify(exactly = 1) { repo.identifyStaff("4321", any()) }
        coVerify(exactly = 1) { repo.clockInConSelfie("4321", any(), any(), any()) }
        coVerify { repo.clockInConSelfie("1111", null, foto, null) }
    }

    @Test fun `401, 403, 429 y sin red no tocan la cajita`() = runTest {
        val mandar = dedo.conPinGuardado("4321")
        for (falla in listOf(
            ErrorDelServidor("Tu sesión terminó. Vuelve a iniciar sesión."),                // 401
            ErrorDelServidor("No tienes permiso para checar aquí.", "FORBIDDEN"),           // 403
            ErrorDelServidor("Demasiados intentos. Espera unos minutos."),                  // 429
            Exception("Sin conexión. Revisa tu internet e inténtalo de nuevo."),            // sin red o tiempo agotado
        )) {
            coEvery { repo.identifyStaff("4321", dedo.suHuella) } returns Result.failure(falla)

            checador.identificar(mandar.pin, mandar)

            assertEquals(falla.message, checador.error)
        }
        // Y en un paso después de identificarse.
        coEvery { repo.identifyStaff("4321", dedo.suHuella) } returns Result.success(persona("st-1"))
        coEvery { repo.clockOut("4321", null, dedo.suHuella) } returns Result.failure(ErrorDelServidor("No tienes permiso.", "FORBIDDEN"))
        checador.identificar(mandar.pin, mandar)
        checador.conSuPin { pin, huella -> repo.clockOut(pin, null, huella) }

        assertEquals(TimeClockScreen.IDENTIFIED, checador.pantalla)
        assertEquals("4321", dedo.guardado())
        coVerify(exactly = 0) { dedo.sinc.pedirAhora(any(), any()) }
    }
}
