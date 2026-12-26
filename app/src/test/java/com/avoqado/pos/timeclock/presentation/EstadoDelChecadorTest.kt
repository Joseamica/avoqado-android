package com.avoqado.pos.timeclock.presentation

import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DedoDePrueba
import com.avoqado.pos.timeclock.data.ErrorDelServidor
import com.avoqado.pos.timeclock.data.PideInternet
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.timeclock.data.model.LastEntryPayload
import com.avoqado.pos.timeclock.data.model.StaffData
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    private val checador = EstadoDelChecador(repo, "v1", dedo.dedoAPin, alcance) { it.substring(11, 16) }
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
        coEvery { repo.startBreak(any(), any(), any()) } returns Result.success(null)
        coEvery { repo.endBreak(any(), any(), any()) } returns Result.success(Unit)
        coEvery { repo.clockOut(any(), any(), any(), any()) } returns Result.success(null)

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
        coEvery { repo.clockOut("4321", null, dedo.suHuella, null) } returns Result.failure(ErrorDelServidor("No tienes permiso.", "FORBIDDEN"))
        checador.identificar(mandar.pin, mandar)
        checador.conSuPin { pin, huella -> repo.clockOut(pin, null, huella) }

        assertEquals(TimeClockScreen.IDENTIFIED, checador.pantalla)
        assertEquals("4321", dedo.guardado())
        coVerify(exactly = 0) { dedo.sinc.pedirAhora(any(), any()) }
    }

    // MARK: - W3' · tras un rechazo o una respuesta perdida, la hoja relee y dice SÓLO lo que el SERVIDOR tiene (hz:45c542ef:D1)

    private val yaAdentro = ErrorDelServidor("Ya tienes entrada registrada. Primero marca la salida.", null, 400)
    private val sinEntrada = ErrorDelServidor("No tienes entrada registrada", null, 400)
    private fun turnoCerrado(clockOutTime: String? = null) = ErrorDelServidor("Ese turno ya se cerró.", "TURNO_YA_CERRADO", 409, clockOutTime)
    private val sinRespuesta = com.avoqado.pos.timeclock.data.SinRespuesta("Sin conexión. El reloj necesita internet para registrar tu turno; revisa la red e inténtalo de nuevo.")
    private val entrada = "2026-12-09T20:20:00.000Z"
    private val salida = "2026-12-10T02:05:00.000Z"
    private val entradaSinRed = "Sin conexión: no se pudo confirmar tu entrada. Inténtalo otra vez: si ya quedó, no se repite."
    private val salidaSinRed = "Sin conexión: no se pudo confirmar tu salida. Inténtalo otra vez: si ya quedó, no se repite."
    private fun adentro(turno: String? = "te-1", desde: String = entrada) = persona("st-1").copy(clockedIn = true, clockInTime = desde, entryId = turno)
    private fun afuera(ultimo: LastEntryPayload?) = persona("st-1").copy(lastEntry = ultimo)

    @Test fun `Entrada sin respuesta no relee - dice el aviso y el siguiente toque, con su 400, relee sin registrada`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(Result.success(persona("st-1")), Result.success(adentro()))
        coEvery { repo.clockIn("2468", null, null) } returnsMany listOf(Result.failure(sinRespuesta), Result.failure(yaAdentro))

        checador.identificar("2468", null)
        assertTrue(checador.checarEntrada { pin, huella -> repo.clockIn(pin, null, huella) }.isFailure)

        assertEquals(entradaSinRed, checador.error)
        assertEquals("La línea de estado dice «Sin confirmar», no «No tienes entrada registrada»", true, checador.sinConfirmar)
        assertEquals("Sin red no es error: va en color neutro", true, checador.neutro)
        coVerify(exactly = 1) { repo.identifyStaff(any(), any()) }   // W9: una caída no manda otra petición ni gasta otro intento de PIN

        val r = checador.checarEntrada { pin, huella -> repo.clockIn(pin, null, huella) }
        assertTrue("Nunca «Entrada registrada»: la caja no sabe si fue este toque", r.isFailure)
        assertEquals("Ya tienes entrada desde las 20:20.", checador.error)
        assertEquals("Lo que dice el SERVIDOR va en color neutro, no de error", true, checador.neutro)
        assertEquals("El botón ya dice Salida", true, checador.staffData?.clockedIn)
        assertEquals("La relectura confirma: ya no está «Sin confirmar»", false, checador.sinConfirmar)
    }

    @Test fun `Sin respuesta o 5xx no releen y dicen su aviso`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(persona("st-1"))
        checador.identificar("2468", null)
        for ((falla, aviso) in listOf(
            sinRespuesta to entradaSinRed,
            ErrorDelServidor("El servidor tuvo un problema. Inténtalo de nuevo.", null, 503) to
                "No se pudo confirmar tu entrada. Inténtalo otra vez: si ya quedó, no se repite.",
        )) {
            coEvery { repo.clockIn("2468", null, null) } returns Result.failure(falla)
            assertTrue(checador.checarEntrada { pin, huella -> repo.clockIn(pin, null, huella) }.isFailure)
            assertEquals(aviso, checador.error)
            assertEquals(true, checador.sinConfirmar)
        }
        coVerify(exactly = 1) { repo.identifyStaff(any(), any()) }
    }

    private val pideInternet = "Sin conexión: para iniciar tu descanso se necesita internet."

    @Test fun `Iniciar descanso sin internet dice que lo necesita, en color neutro y sin quedar por confirmar`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(adentro().copy(sinInternet = true))
        checador.identificar("2468", null)

        checador.elegirDescanso()

        assertEquals(TimeClockScreen.IDENTIFIED to pideInternet, checador.pantalla to checador.error)
        assertEquals(listOf(true, false), listOf(checador.neutro, checador.sinConfirmar))
    }

    @Test fun `Si el internet volvio con la hoja abierta, Iniciar descanso ya no dice Sin conexion`() = runTest {
        val sinRed = adentro().copy(sinInternet = true)
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(Result.success(sinRed), Result.success(adentro()))
        checador.identificar("2468", null)

        checador.elegirDescanso()

        assertEquals(TimeClockScreen.BREAK_SELECTION to null, checador.pantalla to checador.error)
        assertEquals("La hoja ya dice lo que el SERVIDOR tiene", false, checador.staffData?.sinInternet)
    }

    @Test fun `Al volver el internet, quien ya estaba en descanso no empieza otro`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returnsMany
            listOf(Result.success(adentro().copy(sinInternet = true)), Result.success(adentro().copy(onBreak = true)))
        checador.identificar("2468", null)

        checador.elegirDescanso()

        assertEquals(TimeClockScreen.IDENTIFIED, checador.pantalla)
        assertEquals("El botón ya dice «Terminar descanso»", true, checador.staffData?.onBreak)
    }

    @Test fun `Con internet, Iniciar descanso no pregunta otra vez quien es`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(adentro())
        checador.identificar("2468", null)

        checador.elegirDescanso()

        assertEquals(TimeClockScreen.BREAK_SELECTION, checador.pantalla)
        coVerify(exactly = 1) { repo.identifyStaff(any(), any()) }
    }

    @Test fun `Si lo que tenia guardado no ha subido, el descanso no empieza y lo dice en color neutro`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(adentro())
        checador.identificar("2468", null)

        checador.checarDescanso { _, _ -> Result.failure<Unit>(PideInternet()) }

        assertEquals(pideInternet, checador.error)
        assertEquals(listOf(true, false), listOf(checador.neutro, checador.sinConfirmar))
    }

    @Test fun `El descanso cuya respuesta se perdio ya habia empezado - el segundo toque lo dice sin rojo`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returnsMany
            listOf(Result.success(adentro()), Result.success(adentro().copy(onBreak = true)))
        checador.identificar("2468", null)
        checador.elegirDescanso()

        val rechazo = ErrorDelServidor("No tienes entrada registrada o ya estás en descanso", null, 400)
        checador.checarDescanso { _, _ -> Result.failure<Unit>(rechazo) }

        assertEquals(TimeClockScreen.IDENTIFIED to "Ya estás en descanso.", checador.pantalla to checador.error)
        assertEquals(true, checador.neutro)
    }

    @Test fun `Reintentar el descanso sin respuesta es el mismo toque, y elegirlo de nuevo es otro (Codex c5 #5)`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(adentro())
        checador.identificar("2468", null)
        checador.elegirDescanso()
        val llave = checador.llaveDelDescanso

        checador.checarDescanso { _, _ -> Result.failure<Unit>(sinRespuesta) }

        assertEquals(TimeClockScreen.BREAK_SELECTION to llave, checador.pantalla to checador.llaveDelDescanso)
        checador.pantalla = TimeClockScreen.IDENTIFIED   // «Cancelar»
        checador.elegirDescanso()
        assertNotEquals(llave, checador.llaveDelDescanso)
    }

    @Test fun `Si el descanso que reintenta ya termino en otro aparato, relee y vuelve a la persona (Codex c6 #3)`() = runTest {
        val fuera = StaffData(id = "ana", name = "Ana", clockedIn = false)
        for (ahora in listOf(adentro(), fuera)) {
            coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(Result.success(adentro()), Result.success(ahora))
            checador.identificar("2468", null)
            checador.elegirDescanso()

            val r = checador.checarDescanso { _, _ -> Result.failure<Unit>(ErrorDelServidor("Ese descanso ya terminó.", null, 400)) }

            assertTrue("Sin acuse de «Descanso iniciado»", r.isFailure)
            assertEquals(TimeClockScreen.IDENTIFIED to "Ese descanso ya terminó.", checador.pantalla to checador.error)
            assertEquals(ahora.clockedIn, checador.staffData?.clockedIn)
        }
    }

    @Test fun `Cambiar usuario mientras relee descarta la relectura en silencio`() = runTest {
        val relectura = CompletableDeferred<Result<StaffData>>()
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(persona("st-1"))
        coEvery { repo.clockIn("2468", null, null) } returns Result.failure(yaAdentro)
        checador.identificar("2468", null)
        coEvery { repo.identifyStaff("2468", null) } coAnswers { relectura.await() }

        val toque = launch { checador.checarEntrada { pin, huella -> repo.clockIn(pin, null, huella) } }
        runCurrent()
        checador.empezarDeNuevo()   // «Cambiar usuario»: el teclado espera a la siguiente persona
        relectura.complete(Result.success(adentro()))
        toque.join()

        assertEquals(TimeClockScreen.PIN_ENTRY, checador.pantalla)
        assertNull("El teclado de la siguiente persona no dice la entrada de la anterior", checador.error)
        assertNull(checador.staffData)
    }

    @Test fun `La misma persona que vuelve a identificarse mientras relee no recibe la relectura vieja`() = runTest {
        val relectura = CompletableDeferred<Result<StaffData>>()
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(persona("st-1"))
        coEvery { repo.clockIn("2468", null, null) } returns Result.failure(yaAdentro)
        checador.identificar("2468", null)
        coEvery { repo.identifyStaff("2468", null) } coAnswers { relectura.await() }

        val toque = launch { checador.checarEntrada { pin, huella -> repo.clockIn(pin, null, huella) } }
        runCurrent()
        checador.empezarDeNuevo()
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(persona("st-1"))
        checador.identificar("2468", null)   // otro intento de la hoja
        relectura.complete(Result.success(adentro()))
        toque.join()

        assertNull(checador.error)
        assertEquals(false, checador.staffData?.clockedIn)
    }

    @Test fun `Entrada rechazada (la marco otra caja) dice desde cuando tiene entrada y pone la hoja al dia`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(Result.success(persona("st-1")), Result.success(adentro()))
        coEvery { repo.clockIn("2468", null, null) } returns Result.failure(yaAdentro)

        checador.identificar("2468", null)
        val r = checador.checarEntrada { pin, huella -> repo.clockIn(pin, null, huella) }

        assertTrue(r.isFailure)
        assertEquals("Ya tienes entrada desde las 20:20.", checador.error)
        assertEquals(entrada, checador.staffData?.clockInTime)
    }

    @Test fun `Foto de entrada rechazada porque ya tiene entrada vuelve a la persona con Salida`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(
            Result.success(persona("st-1", conFoto = true)), Result.success(adentro().copy(requireClockInPhoto = true)),
        )
        coEvery { repo.clockInConSelfie("2468", null, any(), null) } returns Result.failure(yaAdentro)

        checador.identificar("2468", null)
        checador.pantalla = TimeClockScreen.SELFIE
        val r = checador.checarEntrada { pin, huella -> repo.clockInConSelfie(pin, null, byteArrayOf(1), huella) }

        assertTrue(r.isFailure)
        assertEquals("Ya no está en «Foto de entrada»", TimeClockScreen.IDENTIFIED, checador.pantalla)
        assertEquals(true, checador.staffData?.clockedIn)
        assertEquals("Ya tienes entrada desde las 20:20.", checador.error)
    }

    @Test fun `Salida manda el turno que ensena la hoja y da las horas netas del SERVIDOR`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(adentro("te-1"))
        coEvery { repo.clockOut("2468", null, null, "te-1") } returns Result.success(7.5)

        checador.identificar("2468", null)
        val r = checador.checarSalida { pin, huella, turno -> repo.clockOut(pin, null, huella, turno) }

        assertEquals(7.5, r.getOrNull())
        coVerify { repo.clockOut("2468", null, null, "te-1") }
    }

    @Test fun `Salida sin respuesta y el siguiente toque con su 409 dice a que hora se cerro, sin Salida registrada`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(
            Result.success(adentro("te-1")),
            Result.success(afuera(LastEntryPayload(id = "te-1", clockInTime = entrada, clockOutTime = salida))),
        )
        coEvery { repo.clockOut("2468", null, null, "te-1") } returnsMany listOf(Result.failure(sinRespuesta), Result.failure(turnoCerrado(salida)))

        checador.identificar("2468", null)
        assertTrue(checador.checarSalida { pin, huella, turno -> repo.clockOut(pin, null, huella, turno) }.isFailure)
        assertEquals(salidaSinRed, checador.error)
        assertEquals("No sigue diciendo «Trabajando» como si nada", true, checador.sinConfirmar)
        coVerify(exactly = 1) { repo.identifyStaff(any(), any()) }

        val r = checador.checarSalida { pin, huella, turno -> repo.clockOut(pin, null, huella, turno) }
        assertTrue(r.isFailure)
        assertEquals("Tu último turno se cerró a las 02:05.", checador.error)
        assertEquals(true, checador.neutro)
        assertEquals(false, checador.sinConfirmar)
        assertEquals(false, checador.staffData?.clockedIn)
    }

    @Test fun `Salida sin respuesta con el turno todavia abierto dice el aviso de sin conexion`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(adentro("te-1"))
        coEvery { repo.clockOut("2468", null, null, "te-1") } returns Result.failure(sinRespuesta)

        checador.identificar("2468", null)
        assertTrue(checador.checarSalida { pin, huella, turno -> repo.clockOut(pin, null, huella, turno) }.isFailure)

        assertEquals(salidaSinRed, checador.error)
        assertEquals(true, checador.sinConfirmar)
        assertEquals("El botón «Salida» sigue para reintentar", "te-1", checador.staffData?.entryId)
        coVerify(exactly = 1) { repo.identifyStaff(any(), any()) }
    }

    @Test fun `TURNO_YA_CERRADO con la hora en el 409 y otro turno abierto ensena el nuevo y dice cuando se cerro`() = runTest {
        val nuevo = "2026-12-10T02:10:00.000Z"
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(Result.success(adentro("te-1")), Result.success(adentro("te-2", nuevo)))
        coEvery { repo.clockOut("2468", null, null, "te-1") } returns Result.failure(turnoCerrado(salida))

        checador.identificar("2468", null)
        val r = checador.checarSalida { pin, huella, turno -> repo.clockOut(pin, null, huella, turno) }

        assertTrue(r.isFailure)
        assertEquals("Ese turno ya se cerró a las 02:05.", checador.error)
        assertEquals("La hoja enseña el turno abierto de verdad", "te-2", checador.staffData?.entryId)
        coVerify(exactly = 0) { repo.clockOut(any(), any(), any(), "te-2") }
    }

    @Test fun `TURNO_YA_CERRADO sin hora y otro turno abierto dice Ese turno ya se cerro`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(
            Result.success(adentro("te-1")), Result.success(adentro("te-2", "2026-12-10T02:10:00.000Z")),
        )
        coEvery { repo.clockOut("2468", null, null, "te-1") } returns Result.failure(turnoCerrado())

        checador.identificar("2468", null)
        checador.checarSalida { pin, huella, turno -> repo.clockOut(pin, null, huella, turno) }

        assertEquals("Ese turno ya se cerró.", checador.error)
    }

    @Test fun `TURNO_YA_CERRADO con hora y la relectura falla dice la hora del 409`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(Result.success(adentro("te-1")), Result.failure(sinRespuesta))
        coEvery { repo.clockOut("2468", null, null, "te-1") } returns Result.failure(turnoCerrado(salida))

        checador.identificar("2468", null)
        checador.checarSalida { pin, huella, turno -> repo.clockOut(pin, null, huella, turno) }

        assertEquals("Ese turno ya se cerró a las 02:05.", checador.error)
        assertEquals(true, checador.neutro)
    }

    @Test fun `Cambiar usuario mientras la accion espera descarta su resultado - ni aviso ni registrada en el teclado`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(persona("st-1"))
        checador.identificar("2468", null)
        for (desenlace in listOf<Result<Unit>>(Result.failure(sinRespuesta), Result.success(Unit))) {
            val respuesta = CompletableDeferred<Result<Unit>>()
            coEvery { repo.clockIn("2468", null, null) } coAnswers { respuesta.await() }
            var r: Result<Unit>? = null
            val toque = launch { r = checador.checarEntrada { pin, huella -> repo.clockIn(pin, null, huella) } }
            runCurrent()
            checador.empezarDeNuevo()   // «Cambiar usuario» con la Entrada en vuelo
            respuesta.complete(desenlace)
            toque.join()

            assertNull("El teclado de la siguiente persona no dice el aviso de la anterior", checador.error)
            assertTrue("Sin «Entrada registrada» para la siguiente persona", r!!.isFailure)
            assertEquals(TimeClockScreen.PIN_ENTRY, checador.pantalla)
            assertEquals(false, checador.sinConfirmar)
            checador.identificar("2468", null)
        }
    }

    @Test fun `HUELLA_PIN_VIEJO de la persona anterior no saca a la que ya se identifico`() = runTest {
        val mandar = dedo.conPinGuardado("4321")
        coEvery { repo.identifyStaff("4321", dedo.suHuella) } returns Result.success(persona("st-1"))
        coEvery { repo.identifyStaff("5555", null) } returns Result.success(persona("st-2"))
        val respuesta = CompletableDeferred<Result<Unit>>()
        coEvery { repo.clockIn("4321", null, dedo.suHuella) } coAnswers { respuesta.await() }

        checador.identificar(mandar.pin, mandar)
        val toque = launch { checador.conSuPin { pin, huella -> repo.clockIn(pin, null, huella) } }
        runCurrent()
        checador.empezarDeNuevo()
        checador.identificar("5555", null)
        respuesta.complete(pinViejo())
        toque.join()

        assertEquals("st-2", checador.staffData?.id)
        assertEquals(TimeClockScreen.IDENTIFIED, checador.pantalla)
        assertNull(checador.error)
        dedo.esperarQueSeQuite()   // la cajita sí suelta el PIN viejo
    }

    @Test fun `Salida rechazada sin turno abierto y el ultimo es otro dice Ese turno ya se cerro`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(
            Result.success(adentro("te-1")),
            Result.success(afuera(LastEntryPayload(id = "te-0", clockInTime = "2026-12-08T15:00:00.000Z", clockOutTime = "2026-12-10T03:00:00.000Z"))),
        )
        coEvery { repo.clockOut("2468", null, null, "te-1") } returns Result.failure(sinEntrada)

        checador.identificar("2468", null)
        checador.checarSalida { pin, huella, turno -> repo.clockOut(pin, null, huella, turno) }

        assertEquals("No da la hora de otro turno", "Ese turno ya se cerró.", checador.error)
        assertEquals(false, checador.staffData?.clockedIn)
    }

    @Test fun `Otros rechazos no releen`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(persona("st-1"))
        checador.identificar("2468", null)
        for (falla in listOf(
            ErrorDelServidor("PIN inválido", null, 401),
            ErrorDelServidor("Tu turno de ayer quedó sin salida.", "SALIDA_OLVIDADA", 400),
        )) {
            coEvery { repo.clockIn("2468", null, null) } returns Result.failure(falla)
            val r = checador.checarEntrada { pin, huella -> repo.clockIn(pin, null, huella) }
            assertTrue(r.isFailure)
            assertEquals(falla.message, checador.error)
        }
        coVerify(exactly = 1) { repo.identifyStaff(any(), any()) }
    }

    // MARK: - Sin internet (hz:45c542ef:D4)

    private fun recordada(id: String = "st-1") = persona(id).copy(firma = "f", sinInternet = true)
    private fun chocada(code: String, clockOutTime: String? = null) = ErrorDelServidor("Lo que dice el SERVIDOR.", code, 409, clockOutTime, llave = "k-1")

    @Test fun `Sin internet entra quien la caja recuerda, y no se le guarda el PIN a ningun dedo`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(recordada())
        checador.recordar(dedo.primeraVez())
        checador.identificar("2468", checador.primeraVez)

        assertEquals(TimeClockScreen.IDENTIFIED, checador.pantalla)
        assertNull("Sólo el SERVIDOR dice que ese PIN es del dedo", dedo.guardado())
    }

    @Test fun `Sin internet el dedo sólo vale como su persona`() = runTest {
        val mandar = dedo.conPinGuardado("4321")
        coEvery { repo.identifyStaff("4321", dedo.suHuella) } returns Result.success(recordada("st-otra"))
        checador.identificar(mandar.pin, mandar)
        assertEquals("Ese PIN ya es de otra persona", TimeClockScreen.PIN_ENTRY, checador.pantalla)
        assertNull(checador.staffData)
        assertEquals(com.avoqado.pos.timeclock.data.NO_TE_CONOCE_SIN_INTERNET, checador.error)

        coEvery { repo.identifyStaff("4321", dedo.suHuella) } returns Result.success(recordada("st-1"))
        checador.identificar(mandar.pin, mandar)
        assertEquals(TimeClockScreen.IDENTIFIED, checador.pantalla)
    }

    @Test fun `Sin conexion al identificarse no va en rojo de error`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.failure(com.avoqado.pos.timeclock.data.SinRespuesta("Sin conexión. Este aparato…"))
        checador.identificar("2468", null)
        assertEquals("Sin conexión. Este aparato…", checador.error)
        assertEquals(true, checador.neutro)

        coEvery { repo.identifyStaff("2468", null) } returns Result.failure(ErrorDelServidor("PIN inválido", null, 401))
        checador.identificar("2468", null)
        assertEquals(false, checador.neutro)
    }

    @Test fun `Un rechazo a lo que se guardo en la caja lo quita de la fila, relee y dice lo de hoy`() = runTest {
        coEvery { repo.olvidarChecada("k-1") } returns Unit
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(Result.success(persona("st-1")), Result.success(adentro()))
        coEvery { repo.clockIn("2468", null, null) } returns Result.failure(chocada("YA_TIENE_ENTRADA"))

        checador.identificar("2468", null)
        checador.checarEntrada { pin, huella -> repo.clockIn(pin, null, huella) }

        assertEquals("Ya tienes entrada desde las 20:20.", checador.error)
        io.mockk.coVerifyOrder {
            repo.olvidarChecada("k-1")   // antes de releer: si no, la hoja seguiría contando esa Entrada
            repo.identifyStaff("2468", null)
        }
    }

    @Test fun `Si la hoja ya es de otra persona, lo rechazado sigue en la fila`() = runTest {
        val respuesta = CompletableDeferred<Result<Unit>>()
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(persona("st-1"))
        coEvery { repo.clockIn("2468", null, null) } coAnswers { respuesta.await() }
        checador.identificar("2468", null)
        val toque = launch { checador.checarEntrada { pin, huella -> repo.clockIn(pin, null, huella) } }
        runCurrent()
        checador.empezarDeNuevo()
        respuesta.complete(Result.failure(chocada("YA_TIENE_ENTRADA")))
        toque.join()

        coVerify(exactly = 0) { repo.olvidarChecada(any()) }
    }

    @Test fun `La Salida que no encontro su entrada lo dice como el SERVIDOR, no que el turno se cerro`() = runTest {
        coEvery { repo.olvidarChecada("k-1") } returns Unit
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(Result.success(adentro("te-1")), Result.success(persona("st-1")))
        checador.identificar("2468", null)
        checador.checarSalida<Unit> { _, _, _ -> Result.failure(chocada("ENTRADA_NO_ENCONTRADA")) }
        assertEquals("Lo que dice el SERVIDOR.", checador.error)

        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(Result.success(adentro("te-1")), Result.failure(sinRespuesta))
        checador.identificar("2468", null)
        checador.checarSalida<Unit> { _, _, _ -> Result.failure(chocada("YA_TIENE_SALIDA", salida)) }
        assertEquals("Ese turno ya se cerró a las 02:05.", checador.error)
    }

    @Test fun `Un descanso rechazado relee y sale de Tipo de descanso si ya no toca`() = runTest {
        coEvery { repo.olvidarChecada("k-1") } returns Unit
        coEvery { repo.identifyStaff("2468", null) } returnsMany listOf(Result.success(adentro()), Result.success(adentro().copy(onBreak = true)))
        checador.identificar("2468", null)
        checador.pantalla = TimeClockScreen.BREAK_SELECTION
        checador.checarDescanso<Unit> { _, _ -> Result.failure(chocada("YA_TIENE_SALIDA")) }

        assertEquals(TimeClockScreen.IDENTIFIED, checador.pantalla)
        assertEquals("Lo que dice el SERVIDOR.", checador.error)
        assertEquals("El botón ya dice «Terminar descanso»", true, checador.staffData?.onBreak)
    }

    @Test fun `El acuse dice si quedo guardado en la caja`() {
        val conRed = com.avoqado.pos.timeclock.data.ChecadaRegistrada()
        val sinRed = conRed.copy(guardadaAqui = true, sinConexion = true)
        assertEquals("Entrada registrada a las 09:02.", acuseDeLaChecada("Entrada", " registrada", "09:02", conRed))
        assertEquals("Entrada a las 09:02, con tu foto · Sin conexión: se guardó en este aparato y sube sola.",
            acuseDeLaChecada("Entrada", " registrada", "09:02", sinRed, ", con tu foto"))
        assertEquals("Descanso iniciado a las 09:02 · Se guardó en este aparato y sube solo.",
            acuseDeLaChecada("Descanso iniciado", "", "09:02", sinRed.copy(sinConexion = false)))
    }

    @Test fun `El acuse de una salida que llego a un turno ya cerrado no dice registrada`() {
        val r = com.avoqado.pos.timeclock.data.ChecadaRegistrada(horas = 0.0, cerradoA = "2026-12-26T02:00:00.000Z")
        assertEquals("Ese turno ya se cerró a las 20:00. Tu salida de las 04:00 quedó anotada para tu gerente.", acuseDeLaSalida("04:00", r, "20:00"))
        assertEquals("Ese turno ya se cerró. Tu salida de las 04:00 quedó anotada para tu gerente.", acuseDeLaSalida("04:00", r, null))
        assertEquals("Salida registrada a las 18:00. Trabajaste 8 h 30 min.", acuseDeLaSalida("18:00", r.copy(horas = 8.5, cerradoA = null), null))
    }

    // MARK: - T2 · «Hola, X» no se queda abierto (como un kiosco)

    @Test fun `Identificado y 60 s sin tocar nada vuelve al teclado, y un toque reinicia la cuenta`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(persona("st-1"))
        var vueltas = 0
        backgroundScope.launch { checador.volverAlInicioSinTocar { vueltas++ } }
        checador.identificar("2468", null)

        advanceTimeBy(59_000); runCurrent()
        assertEquals(TimeClockScreen.IDENTIFIED, checador.pantalla)
        checador.tocaron()
        advanceTimeBy(59_000); runCurrent()
        assertEquals("El toque reinició la cuenta", TimeClockScreen.IDENTIFIED, checador.pantalla)
        advanceTimeBy(1_001); runCurrent()

        assertEquals(TimeClockScreen.PIN_ENTRY, checador.pantalla)
        assertNull("Nadie checa por otra persona", checador.staffData)
        assertEquals(1, vueltas)
    }

    @Test fun `Mientras espera al SERVIDOR no vuelve al teclado y cuenta otra vez al contestar`() = runTest {
        coEvery { repo.identifyStaff("2468", null) } returns Result.success(persona("st-1"))
        backgroundScope.launch { checador.volverAlInicioSinTocar {} }
        checador.identificar("2468", null)

        backgroundScope.launch { checador.conSuPin { _, _ -> delay(90_000); Result.success(Unit) } }
        advanceTimeBy(91_000); runCurrent()
        assertEquals(TimeClockScreen.IDENTIFIED, checador.pantalla)
        advanceTimeBy(60_001); runCurrent()
        assertEquals(TimeClockScreen.PIN_ENTRY, checador.pantalla)
    }
}
