package com.avoqado.pos.kiosk

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.kiosk.data.KioskCheckInApi
import com.avoqado.pos.kiosk.data.KioskCheckInApi.CodeConfirmed
import com.avoqado.pos.kiosk.data.KioskCheckInApi.CodeRequest
import com.avoqado.pos.kiosk.data.KioskPhone
import com.avoqado.pos.kiosk.data.KioskRosterDto
import com.avoqado.pos.kiosk.data.KioskTap
import com.avoqado.pos.kiosk.domain.KioskCodePanel.Note
import com.avoqado.pos.kiosk.domain.KioskCodePanel.Stage
import com.avoqado.pos.kiosk.domain.KioskContent
import com.avoqado.pos.kiosk.domain.KioskDriver
import com.avoqado.pos.kiosk.domain.KioskNotice
import com.avoqado.pos.kiosk.domain.KioskPack
import com.avoqado.pos.kiosk.domain.KioskPerson
import com.avoqado.pos.kiosk.domain.KioskState
import com.avoqado.pos.kiosk.domain.casillasDelCodigo
import com.avoqado.pos.kiosk.domain.contadorDeLlegadas
import com.avoqado.pos.kiosk.domain.textoDeBienvenida
import com.avoqado.pos.kiosk.domain.textoDelPanel
import com.avoqado.pos.reservations.data.ReservationActionsRetrier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException

/**
 * La llegada con código en el kiosco (hz:d46b99a0): la alumna toca su nombre, le llega un código y lo teclea en SU panel.
 * Cada punto de la ficha A3, una prueba. Lo que contesta el SERVIDOR manda; el toque nunca guarda nada en la cola.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KioskCodigoDriverTest {

    private val dispatcher = StandardTestDispatcher()

    @get:Rule
    val mainRule = MainDispatcherRule(dispatcher)

    private val C = "2026-11-28T19:20:00.000Z"
    private val ana = KioskPerson("r1", "Ana Ruiz", false, "Cama 4", partySize = 2)
    private val bea = KioskPerson("r2", "Bea Soto", false)

    private fun lista(
        people: List<KioskPerson> = listOf(ana, bea),
        arrived: Int = 0,
        expected: Int = 3,
        clase: String = "c1",
    ) = KioskRosterDto("Yoga", "2026-11-28T19:00:00.000Z", "María", people, C, 1_200_000, arrived, expected, clase)

    private fun sent(
        whatsapp: Boolean = true,
        hint: String? = "34",
        resendInMs: Long = 30_000,
        reused: Boolean = false,
        attemptsLeft: Int = 3,
    ) = CodeRequest.Sent(hint, null, whatsapp, false, attemptsLeft, 2, resendInMs, reused)

    private fun ok(checkedInNow: Boolean = true, already: Boolean = false, attemptsLeft: Int = 2) =
        CodeConfirmed(already, checkedInNow, attemptsLeft, "Ana Ruiz", "Cama 4")

    /** Lo que el SERVIDOR ya da por llegado: la lista por default lo trae (con sus lugares) en cuanto se confirma. */
    private val servidor = mutableSetOf<String>()

    private fun listaDelServidor() = listOf(ana, bea).let { gente ->
        lista(
            people = gente.map { if (it.reservationId in servidor) it.copy(checkedIn = true) else it },
            arrived = gente.filter { it.reservationId in servidor }.sumOf { it.partySize },
        )
    }

    private val api = mockk<KioskCheckInApi>().also {
        coEvery { it.roster() } coAnswers { Result.success(listaDelServidor()) }
        coEvery { it.requestCode(any(), any()) } returns Result.success(sent())
        coEvery { it.confirmCode(any(), any(), any(), any()) } coAnswers { servidor += firstArg<String>(); Result.success(ok()) }
    }
    private val dao = FakeReservationDao()
    private val retrier = mockk<ReservationActionsRetrier>().also { coEvery { it.drain(any()) } returns emptyMap() }

    // Perezoso: KioskState toma Dispatchers.Main al construirse, y la regla lo cambia hasta que empieza la prueba.
    private val kiosk by lazy { KioskState() }

    /** 🔴 Al terminar se APAGA el kiosco: su reloj de 15 s nunca se queda quieto y `runTest` giraría sin fin. */
    private fun prueba(cuerpo: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try {
            cuerpo()
        } finally {
            kiosk.setEnabled(false)
            runCurrent()
        }
    }

    @After
    fun nadaEnLaCola() {
        // Punto 8: el toque por nombre nunca guarda una llegada en el aparato.
        assertEquals(0, dao.rows.count { it.action == KioskTap.ACTION || it.action == KioskPhone.ACTION })
    }

    private fun TestScope.arrancar() {
        KioskDriver(kiosk, mockk(relaxed = true), api, dao, retrier, mockk(relaxed = true)).apply {
            mono = { testScheduler.currentTime * 1_000_000 }
            attach()
        }
        kiosk.setEnabled(true)
        runCurrent()
    }

    /** Como la pantalla: el toque lleva la clase del renglón pintado (Codex r5 #3). */
    private fun TestScope.tocar(p: KioskPerson) {
        kiosk.onCheckIn?.invoke(if (p.classSessionId == null) p.copy(classSessionId = (kiosk.content.value as? KioskContent.Roster)?.classSessionId) else p)
        runCurrent()
    }

    private fun TestScope.teclear(codigo: String) {
        codigo.forEach { kiosk.onCodeDigit?.invoke(it.toString()) }
        runCurrent()
    }

    private fun TestScope.invocar(cb: (() -> Unit)?) {
        cb?.invoke()
        runCurrent()
    }

    private fun roster() = kiosk.content.value as KioskContent.Roster
    private fun panel(id: String = "r1") = roster().panels.getValue(id)
    private fun persona(id: String) = roster().people.first { it.reservationId == id }

    // MARK: - 1. Tocar un nombre sin ✓

    @Test
    fun `tocar abre su panel y pide el codigo, Reenviar se habilita al cumplirse su espera`() = prueba {
        coEvery { api.requestCode("r1", any()) } coAnswers { delay(1_000); Result.success(sent()) }
        arrancar()

        tocar(ana)
        assertEquals("r1", roster().openPanelId)
        assertEquals(Stage.Sending, panel().stage)
        assertEquals("Ana", panel().firstName)

        advanceTimeBy(1_001)
        val p = panel()
        assertEquals(Stage.Enter, p.stage)
        assertTrue(p.viaWhatsapp)
        assertEquals("34", p.phoneHint)
        assertFalse(p.canResend)

        advanceTimeBy(30_000)
        assertTrue(panel().canResend)
        coVerify(exactly = 1) { api.requestCode("r1", any()) }
    }

    @Test
    fun `no se pudo mandar - sin intentos o por otra razon, al mostrador`() = prueba {
        coEvery { api.requestCode("r1", any()) } returns Result.success(CodeRequest.NotSent("SIN_INTENTOS"))
        coEvery { api.requestCode("r2", any()) } returns Result.success(CodeRequest.NotSent("SIN_CONTACTO"))
        arrancar()

        tocar(ana)
        assertEquals(Stage.Mostrador, panel("r1").stage)
        assertEquals(Note.NoAttempts, panel("r1").note)

        tocar(bea)
        assertEquals(Note.CannotSend, panel("r2").note)
    }

    @Test
    fun `Codex r8 1 - si cancela con la peticion en vuelo y llega el tope, no se guarda el teclado`() = prueba {
        coEvery { api.requestCode("r1", any()) } coAnswers { Result.success(sent(attemptsLeft = 3)) } coAndThen {
            delay(1_000); Result.success(CodeRequest.NotSent("SIN_ENTREGAS"))
        } coAndThen { Result.success(CodeRequest.NotSent("CONTACTO_EDITADO")) }
        arrancar()
        tocar(ana)
        advanceTimeBy(30_001)
        invocar(kiosk.onCodeResend)
        invocar(kiosk.onCodeCancel)
        advanceTimeBy(1_001)

        assertNull(roster().panels["r1"])
        tocar(ana)
        coVerify(exactly = 3) { api.requestCode("r1", any()) }
        assertEquals(Stage.Mostrador, panel().stage)
    }

    @Test
    fun `Codex r7 1 - el panel del tope no se guarda al cancelar - volver a tocar el nombre le pregunta otra vez al SERVIDOR`() = prueba {
        // Si recepción corrige el contacto mientras tanto, el teclado guardado aceptaría un código que el SERVIDOR ya rechaza.
        coEvery { api.requestCode("r1", any()) } returnsMany listOf(
            Result.success(sent(attemptsLeft = 3)),
            Result.success(CodeRequest.NotSent("SIN_ENTREGAS")),
            Result.success(CodeRequest.NotSent("CONTACTO_EDITADO")),
        )
        arrancar()
        tocar(ana)
        advanceTimeBy(30_001)
        invocar(kiosk.onCodeResend)
        assertTrue(panel().sinEntregas)

        invocar(kiosk.onCodeCancel)
        tocar(ana)

        coVerify(exactly = 3) { api.requestCode("r1", any()) }
        assertEquals(Stage.Mostrador, panel().stage)
        assertEquals(Note.CannotSend, panel().note)
    }

    @Test
    fun `P1 tope de entregas - la 4a no la manda al mostrador, sigue tecleando sin Reenviar y el codigo bueno registra`() = prueba {
        // Visto en la D3 (29-nov): 3 entregas del MISMO código; la 4.ª el SERVIDOR no la manda (SIN_ENTREGAS). El código
        // que ya le llegó sigue valiendo: se queda en la etapa de teclear, con sus intentos, sin gastar ninguno.
        coEvery { api.requestCode("r1", any()) } returnsMany listOf(
            Result.success(sent(attemptsLeft = 3)),
            Result.success(CodeRequest.NotSent("SIN_ENTREGAS")),
        )
        coEvery { api.confirmCode("r1", "11", any(), any()) } returns Result.failure(KioskCheckInApi.WrongCode(2, false))
        arrancar()
        tocar(ana)
        advanceTimeBy(30_001)
        assertTrue(panel().canResend)

        invocar(kiosk.onCodeResend)

        val p = panel()
        assertEquals(Stage.Enter, p.stage)
        assertNull(p.note)
        assertTrue(p.sinEntregas)
        assertFalse(p.canResend)
        assertEquals(3, p.attemptsLeft)
        assertEquals("Ya pediste el código 3 veces. Si te llegó, escríbelo aquí o pide que te registren en el mostrador", textoDelPanel(p))

        // Uno equivocado: cuenta como siempre y «Reenviar» sigue sin volver.
        teclear("11")
        assertEquals(Note.Wrong, panel().note)
        assertEquals(Stage.Enter, panel().stage)
        assertTrue(panel().sinEntregas)
        invocar(kiosk.onCodeResend)
        coVerify(exactly = 2) { api.requestCode("r1", any()) }

        teclear("07")
        assertTrue(persona("r1").checkedIn)
        coVerify(exactly = 1) { api.confirmCode("r1", "07", any(), any()) }
    }

    @Test
    fun `ya registrada al pedir - palomita y Ya habias registrado tu llegada`() = prueba {
        // Recepción la registró después del último refresco: el SERVIDOR ya la cuenta.
        coEvery { api.requestCode("r1", any()) } coAnswers { servidor += "r1"; Result.success(CodeRequest.AlreadyCheckedIn) }
        arrancar()

        tocar(ana)

        assertTrue(persona("r1").checkedIn)
        assertNull(roster().openPanelId)
        assertFalse("r1" in roster().panels)
        assertEquals(KioskNotice.AlreadyArrived, kiosk.notice.value)
        assertEquals(2, roster().arrivedCount) // Codex r5: sus 2 lugares cuentan aunque ya estuviera registrada
    }

    @Test
    fun `sin red al pedir - gris y Reintentar vuelve a pedir`() = prueba {
        coEvery { api.requestCode("r1", any()) } returnsMany listOf(Result.failure(IOException()), Result.success(sent()))
        arrancar()

        tocar(ana)
        assertEquals(Stage.Mostrador, panel().stage)
        assertEquals(Note.OfflineSend, panel().note)

        invocar(kiosk.onCodeRetry)

        assertEquals(Stage.Enter, panel().stage)
        coVerify(exactly = 2) { api.requestCode("r1", any()) }
    }

    @Test
    fun `r4 9 - un envio reusado no dice Te mandamos, dice si ya te llego y en cuantos s pedir otro`() = prueba {
        coEvery { api.requestCode("r1", any()) } returns
            Result.success(sent(whatsapp = false, hint = null, reused = true, resendInMs = 30_000).copy(retryInSeconds = 12))
        arrancar()
        tocar(ana)

        assertEquals(Stage.Enter, panel().stage)
        assertEquals(12, panel().reusedRetryInSeconds)
        assertEquals("Si ya te llegó el código, úsalo. Puedes pedir otro en 12 s.", textoDelPanel(panel()))
        assertFalse(panel().canResend)

        advanceTimeBy(12_001)
        assertTrue(panel().canResend) // la espera es la del SERVIDOR (retryInSeconds), no los 30 s de resendInMs
        assertEquals("Si ya te llegó el código, úsalo. Puedes pedir otro.", textoDelPanel(panel()))
    }

    @Test
    fun `429 al pedir - mostrador y a los 5 s la lista`() = prueba {
        coEvery { api.requestCode("r1", any()) } returns Result.failure(KioskCheckInApi.Rejected(429, "Demasiadas", "TOO_MANY"))
        arrancar()

        tocar(ana)
        assertEquals(Note.Rejected, panel().note)

        advanceTimeBy(KioskState.NOTICE_MS + 1)
        assertNull(roster().openPanelId)
        assertFalse("r1" in roster().panels)
        assertFalse(persona("r1").checkedIn)
    }

    @Test
    fun `un toque nuevo dentro de los 5 s de un rechazo no lo cierra el reloj viejo`() = prueba {
        coEvery { api.requestCode("r1", any()) } returns Result.failure(KioskCheckInApi.Rejected(429, "Espera"))
        arrancar()
        tocar(ana)

        advanceTimeBy(3_000)
        tocar(ana) // otra petición, otro rechazo: su reloj es el nuevo

        advanceTimeBy(2_001) // vence el reloj del primer rechazo
        assertEquals(Note.Rejected, panel().note)
        assertEquals("r1", roster().openPanelId)

        advanceTimeBy(3_000) // vence el del segundo
        assertFalse("r1" in roster().panels)
    }

    // MARK: - 2. Tocar un nombre con ✓

    @Test
    fun `tocar un renglon con palomita avisa sin tocar la red`() = prueba {
        coEvery { api.roster() } returns Result.success(lista(people = listOf(ana.copy(checkedIn = true), bea), arrived = 2))
        arrancar()

        tocar(ana.copy(checkedIn = true))

        assertEquals(KioskNotice.AlreadyArrived, kiosk.notice.value)
        assertNull(roster().openPanelId)
        coVerify(exactly = 0) { api.requestCode(any(), any()) }
    }

    @Test
    fun `tocar un renglon con palomita no le cierra el panel a otra alumna`() = prueba {
        coEvery { api.roster() } returns Result.success(lista(people = listOf(ana.copy(checkedIn = true), bea), arrived = 2))
        arrancar()
        tocar(bea)

        tocar(ana.copy(checkedIn = true))

        assertEquals("r2", roster().openPanelId)
        assertEquals(KioskNotice.AlreadyArrived, kiosk.notice.value)
    }

    // MARK: - 3. Dígitos y confirmación

    @Test
    fun `al segundo digito confirma sola - palomita, lugares, panel cerrado y Listo que se va a los 5 s`() = prueba {
        arrancar()
        tocar(ana)

        kiosk.onCodeDigit?.invoke("0")
        runCurrent()
        assertEquals("0", panel().digits)
        coVerify(exactly = 0) { api.confirmCode(any(), any(), any(), any()) }

        teclear("7")

        coVerify(exactly = 1) { api.confirmCode("r1", "07", match { it.length == 36 }, any()) }
        assertTrue(persona("r1").checkedIn)
        assertEquals(2, roster().arrivedCount) // partySize de Ana
        assertNull(roster().openPanelId)
        assertFalse("r1" in roster().panels)
        assertEquals(KioskNotice.Arrived("Ana", "Cama 4"), kiosk.notice.value)

        advanceTimeBy(KioskState.NOTICE_MS + 1)
        assertNull(kiosk.notice.value)
    }

    @Test
    fun `ya estaba registrada al confirmar - palomita y sus lugares cuentan una vez`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } coAnswers { servidor += "r1"; Result.success(ok(already = true)) }
        arrancar()
        tocar(ana)

        teclear("07")

        assertTrue(persona("r1").checkedIn)
        assertEquals(2, roster().arrivedCount)
        assertEquals(KioskNotice.AlreadyArrived, kiosk.notice.value)
    }

    @Test
    fun `recepcion la deshizo - sin palomita y a teclear de nuevo`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } returns Result.success(ok(checkedInNow = false, already = true, attemptsLeft = 2))
        arrancar()
        tocar(ana)

        teclear("07")

        assertFalse(persona("r1").checkedIn)
        val p = panel()
        assertEquals(Stage.Enter, p.stage)
        assertEquals("", p.digits)
        assertNull(p.attemptId)
        assertEquals(2, p.attemptsLeft)
    }

    @Test
    fun `codigo incorrecto - intentos del SERVIDOR, y con 0 al mostrador`() = prueba {
        coEvery { api.confirmCode("r1", any(), any(), any()) } returnsMany listOf(
            Result.failure(KioskCheckInApi.WrongCode(2, false)),
            Result.failure(KioskCheckInApi.WrongCode(0, false)),
        )
        arrancar()
        tocar(ana)

        teclear("11")
        var p = panel()
        assertEquals(Stage.Enter, p.stage)
        assertEquals(Note.Wrong, p.note)
        assertEquals(2, p.attemptsLeft)
        assertEquals("", p.digits)
        assertNull(p.attemptId)

        teclear("22")
        p = panel()
        assertEquals(Stage.Mostrador, p.stage)
        assertEquals(Note.NoAttempts, p.note)
    }

    @Test
    fun `codigo incorrecto pero el SERVIDOR ya la tiene - palomita y aviso`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } coAnswers { servidor += "r1"; Result.failure(KioskCheckInApi.WrongCode(1, true)) }
        arrancar()
        tocar(ana)

        teclear("11")

        assertTrue(persona("r1").checkedIn)
        assertEquals(KioskNotice.AlreadyArrived, kiosk.notice.value)
    }

    @Test
    fun `codigo bloqueado o contacto cambiado - al mostrador`() = prueba {
        coEvery { api.confirmCode("r1", any(), any(), any()) } returns Result.failure(KioskCheckInApi.CodeLocked())
        coEvery { api.confirmCode("r2", any(), any(), any()) } returns Result.failure(KioskCheckInApi.ContactChanged())
        arrancar()

        tocar(ana); teclear("07")
        assertEquals(Note.NoAttempts, panel("r1").note)

        tocar(bea); teclear("07")
        assertEquals(Note.CannotSend, panel("r2").note)
    }

    @Test
    fun `la clase se cancela con el panel abierto - 409, sin palomita y a los 5 s la lista`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } returns
            Result.failure(KioskCheckInApi.Rejected(409, "La clase se canceló", "CLASS_CANCELLED"))
        arrancar()
        tocar(ana)

        teclear("07")
        assertEquals(Stage.Mostrador, panel().stage)
        assertEquals(Note.Rejected, panel().note)
        assertFalse(persona("r1").checkedIn)

        advanceTimeBy(KioskState.NOTICE_MS + 1)
        assertNull(roster().openPanelId)
        assertFalse("r1" in roster().panels)
    }

    @Test
    fun `429 al confirmar - mostrador y Cancelar vuelve a la lista`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } returns Result.failure(KioskCheckInApi.Rejected(429, "Espera"))
        arrancar()
        tocar(ana)
        teclear("07")
        assertEquals(Note.Rejected, panel().note)

        invocar(kiosk.onCodeCancel)

        assertNull(roster().openPanelId)
        assertFalse("r1" in roster().panels)
    }

    @Test
    fun `sin red al confirmar - conserva el codigo y Reintentar repite el MISMO attemptId`() = prueba {
        val intentos = mutableListOf<String>()
        coEvery { api.confirmCode("r1", "07", capture(intentos), any()) } returnsMany listOf(
            Result.failure(IOException()),
            // El SERVIDOR sí la había registrado, pero recepción la deshizo después: manda el estado vigente.
            Result.success(ok(checkedInNow = false, already = true)),
        )
        arrancar()
        tocar(ana)

        teclear("07")
        val p = panel()
        assertEquals(Stage.Mostrador, p.stage)
        assertEquals(Note.OfflineConfirm, p.note)
        assertEquals("07", p.digits)
        assertNotNull(p.attemptId)

        invocar(kiosk.onCodeRetry)

        assertEquals(2, intentos.size)
        assertEquals(intentos[0], intentos[1])
        assertFalse(persona("r1").checkedIn)
    }

    @Test
    fun `r6 2 - Cancelar sin red al confirmar suelta el codigo - al reabrir no hay Reintentar y se pide de nuevo`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } returns Result.failure(IOException())
        arrancar()
        tocar(ana); teclear("07")
        assertEquals(Note.OfflineConfirm, panel().note)
        invocar(kiosk.onCodeCancel)
        assertFalse("r1" in roster().panels)

        tocar(ana)

        assertEquals("r1", roster().openPanelId)
        assertEquals(Stage.Enter, panel().stage)
        assertEquals("", panel().digits)
        assertNull(panel().attemptId)
        coVerify(exactly = 2) { api.requestCode("r1", any()) }
    }

    @Test
    fun `r6 2 - Cancelar con la confirmacion en vuelo borra la captura y la respuesta sin red no la restaura`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } coAnswers { delay(2_000); Result.failure(IOException()) }
        arrancar()
        tocar(ana); teclear("07")
        assertEquals(Stage.Confirming, panel().stage)

        invocar(kiosk.onCodeCancel)
        assertEquals("", panel().digits)
        assertNull(panel().attemptId)

        advanceTimeBy(2_001)
        assertEquals("", panel().digits)
        assertNull(panel().attemptId)
        tocar(ana) // ya no hay «Reintentar»: se pide el código otra vez
        assertEquals(Stage.Enter, panel().stage)
        coVerify(exactly = 2) { api.requestCode("r1", any()) }
    }

    @Test
    fun `r6 2 - tocar otro nombre borra cifras y attemptId del panel anterior, tambien en vuelo`() = prueba {
        coEvery { api.confirmCode("r1", any(), any(), any()) } coAnswers { delay(2_000); Result.failure(IOException()) }
        arrancar()
        tocar(ana); teclear("07")

        tocar(bea)
        assertEquals("", panel("r1").digits)
        assertNull(panel("r1").attemptId)

        advanceTimeBy(2_001)
        assertEquals("", panel("r1").digits)
        assertNull(panel("r1").attemptId)
    }

    // MARK: - 4. Reenviar

    @Test
    fun `Reenviar sólo con su espera cumplida, nunca a media peticion, y los intentos los dice el SERVIDOR`() = prueba {
        coEvery { api.requestCode("r1", any()) } coAnswers { delay(1_000); Result.success(sent(attemptsLeft = 3)) }
        coEvery { api.confirmCode(any(), any(), any(), any()) } returns Result.failure(KioskCheckInApi.WrongCode(2, false))
        arrancar()
        tocar(ana)

        invocar(kiosk.onCodeResend) // pidiendo
        advanceTimeBy(1_001)
        invocar(kiosk.onCodeResend) // todavía no se cumple la espera
        coVerify(exactly = 1) { api.requestCode("r1", any()) }

        teclear("11")
        assertEquals(2, panel().attemptsLeft)

        coEvery { api.requestCode("r1", any()) } returns Result.success(sent(attemptsLeft = 2))
        advanceTimeBy(30_000)
        assertTrue(panel().canResend)
        invocar(kiosk.onCodeResend)

        coVerify(exactly = 2) { api.requestCode("r1", any()) }
        assertEquals(2, panel().attemptsLeft)
        assertEquals(Stage.Enter, panel().stage)
    }

    // MARK: - 5. Dos alumnas intercaladas

    @Test
    fun `tocar a Bea con el panel de Ana abierto no cancela a Ana ni le quita la pantalla a Bea`() = prueba {
        coEvery { api.requestCode("r1", any()) } coAnswers { delay(8_000); Result.success(sent()) }
        coEvery { api.requestCode("r2", any()) } returns Result.success(sent())
        arrancar()

        tocar(ana)
        tocar(bea)
        assertEquals("r2", roster().openPanelId)
        assertEquals(Stage.Enter, roster().panels["r2"]!!.stage)

        advanceTimeBy(8_001); runCurrent()
        assertEquals(Stage.Enter, roster().panels["r1"]!!.stage) // Ana sí recibió su código
        assertEquals("r2", roster().openPanelId) // y no le quitó la pantalla a Bea
        coVerify(exactly = 1) { api.requestCode("r1", any()) } // nadie canceló ni repitió a Ana
        assertEquals(0, dao.rows.count { it.action == KioskTap.ACTION })
    }

    @Test
    fun `Ana confirma mientras Bea tiene su panel - Ana recibe su palomita sin taparle el panel a Bea`() = prueba {
        coEvery { api.confirmCode("r1", any(), any(), any()) } coAnswers { delay(5_000); servidor += "r1"; Result.success(ok()) }
        arrancar()
        tocar(ana); teclear("07")
        tocar(bea)

        advanceTimeBy(5_001)

        assertTrue(persona("r1").checkedIn)
        assertEquals("r2", roster().openPanelId)
        assertNull(kiosk.notice.value)
        assertEquals(Stage.Enter, panel("r2").stage)
    }

    // MARK: - 6. Cancelar, 60 s y OK

    @Test
    fun `Cancelar cierra el panel sin cancelar su peticion`() = prueba {
        coEvery { api.requestCode("r1", any()) } coAnswers { delay(3_000); Result.success(sent()) }
        arrancar()
        tocar(ana)

        invocar(kiosk.onCodeCancel)
        assertNull(roster().openPanelId)

        advanceTimeBy(3_001)
        assertEquals(Stage.Enter, panel().stage)
        assertNull(roster().openPanelId)
    }

    @Test
    fun `60 s sin tocar cierran el panel, y OK quita el aviso`() = prueba {
        arrancar()
        tocar(ana)
        advanceTimeBy(KioskState.PANEL_IDLE_MS - 1)
        assertEquals("r1", roster().openPanelId)
        advanceTimeBy(2)
        assertNull(roster().openPanelId)

        tocar(ana); teclear("07")
        assertNotNull(kiosk.notice.value)
        invocar(kiosk.onNoticeOk)
        assertNull(kiosk.notice.value)
    }

    // MARK: - Respuestas que llegan con otra pantalla encima (comprar un paquete)

    private fun TestScope.irAComprar() {
        coEvery { api.packs() } returns Result.success(listOf(KioskCheckInApi.Pack("p1", "10 clases", 150_000, null, 30)))
        invocar(kiosk.onSeePacks)
        assertTrue(kiosk.content.value is KioskContent.Offer)
    }

    @Test
    fun `el codigo que llega con la compra encima no deja el panel atorado y la lista caduca`() = prueba {
        coEvery { api.roster() } returnsMany listOf(
            Result.success(lista().copy(closesInMs = 60_000)),
            Result.failure(IOException()),
        )
        coEvery { api.requestCode("r1", any()) } coAnswers { delay(2_000); Result.success(sent()) }
        arrancar()
        tocar(ana)
        irAComprar()

        advanceTimeBy(2_001) // contesta el SERVIDOR con la oferta a la vista
        invocar(kiosk.onRestart)

        assertEquals(Stage.Enter, panel().stage)

        advanceTimeBy(60_000)
        assertEquals(KioskContent.Welcome, kiosk.content.value)
    }

    @Test
    fun `una llegada aceptada con la compra encima se ve al volver`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } coAnswers { delay(2_000); Result.success(ok()) }
        // «Cancelar» pide la lista al día; sin red, lo que se ve es lo guardado mientras estaba la compra encima.
        coEvery { api.roster() } returnsMany listOf(Result.success(lista()), Result.failure(IOException()))
        arrancar()
        tocar(ana); teclear("07")
        irAComprar()

        advanceTimeBy(2_001)
        invocar(kiosk.onRestart)

        assertTrue(persona("r1").checkedIn)
        assertEquals(2, roster().arrivedCount)
        assertFalse("r1" in roster().panels)
        assertEquals(KioskNotice.Arrived("Ana", "Cama 4"), kiosk.notice.value)
    }

    // MARK: - 7. La lista que llega no borra lo de las personas

    @Test
    fun `la lista nueva conserva paneles y aviso y suelta los de reservas que ya no vienen`() = prueba {
        var llamadas = 0
        coEvery { api.roster() } coAnswers {
            llamadas++
            Result.success(if (llamadas == 1) lista() else lista(people = listOf(ana)))
        }
        arrancar()
        tocar(bea)
        tocar(ana)

        advanceTimeBy(45_001) // pasa el guardia de 25 s y llega la lista sin Bea

        assertTrue("r1" in roster().panels)
        assertFalse("r2" in roster().panels)
    }

    @Test
    fun `la palomita confirmada resiste a la consulta que salio antes y obedece a la que salio despues`() = prueba {
        var llamadas = 0
        coEvery { api.roster() } coAnswers {
            llamadas++
            when (llamadas) {
                1 -> Result.success(lista())
                2 -> { delay(5_000); Result.success(lista()) } // salió ANTES de la confirmación
                3 -> Result.success(listaDelServidor()) // la que se pide al confirmar: el SERVIDOR ya la tiene
                else -> Result.success(lista()) // salió DESPUÉS: recepción la deshizo
            }
        }
        arrancar()

        advanceTimeBy(15_001) // sale la consulta 2
        tocar(ana); teclear("07")
        assertTrue(persona("r1").checkedIn)

        advanceTimeBy(5_000) // vuelve la consulta 2 sin el ✓ de Ana
        assertTrue("salió antes de la confirmación: no manda", persona("r1").checkedIn)
        assertEquals(2, roster().arrivedCount)

        advanceTimeBy(30_000) // la consulta 4 salió después
        assertFalse("salió después: manda la lista", persona("r1").checkedIn)

        tocar(ana)
        coVerify(exactly = 2) { api.requestCode("r1", any()) }
    }

    @Test
    fun `cambio de clase borra paneles, aviso y palomitas retenidas`() = prueba {
        var llamadas = 0
        coEvery { api.roster() } coAnswers {
            llamadas++
            // 1 y 2 (la que se pide al confirmar) son de c1; después cambia la clase.
            Result.success(if (llamadas <= 2) listaDelServidor() else lista(clase = "c2"))
        }
        arrancar()
        tocar(bea)
        tocar(ana); teclear("07")
        assertTrue(persona("r1").checkedIn)

        advanceTimeBy(45_001)

        assertTrue(roster().panels.isEmpty())
        assertNull(roster().openPanelId)
        assertNull(kiosk.notice.value)
        assertFalse(persona("r1").checkedIn)
    }

    // MARK: - 8. Nunca se guarda en la cola; el teléfono ya no es para llegar

    @Test
    fun `el teclado del telefono ya no es para llegar`() = prueba {
        arrancar()
        assertNull(kiosk.onStart)
        tocar(ana); teclear("07")
        coVerify(exactly = 0) { retrier.drain(any()) }
    }

    // MARK: - 9. Sin QR de llegada

    @Test
    fun `no hay QR de llegada`() = prueba {
        arrancar()
        advanceTimeBy(10_000)
        assertNull(kiosk.qr.value)
    }

    // MARK: - 10. Paquetes

    @Test
    fun `comprar manda lo que se enseno y si el paquete cambio lo vuelve a ensenar`() = prueba {
        val viejo = KioskPack("p1", "10 clases", 150_000, null, 30)
        coEvery { api.packCheckout(any(), any(), any(), any()) } returns Result.failure(KioskCheckInApi.PackChanged())
        coEvery { api.packs() } returns Result.success(listOf(KioskCheckInApi.Pack("p1", "10 clases", 170_000, null, 60)))
        arrancar()
        kiosk.show(KioskContent.Offer(customerName = "", packs = listOf(viejo), selectedId = "p1"))
        invocar(kiosk.onBuy)
        "5512345678".forEach { kiosk.onDigit?.invoke(it.toString()) }
        invocar(kiosk.onSearch)

        coVerify { api.packCheckout("p1", "+525512345678", 150_000, 30) }
        val oferta = kiosk.content.value as KioskContent.Offer
        assertTrue(oferta.changed)
        assertEquals("p1", oferta.selectedId)
        assertEquals(170_000, oferta.selected!!.priceCents)
        assertEquals(60, oferta.selected!!.validityDays)
    }

    // MARK: - 11. El contador es del SERVIDOR

    @Test
    fun `el contador usa los lugares del SERVIDOR, no cuantos nombres hay`() = prueba {
        coEvery { api.roster() } returns Result.success(lista(arrived = 5, expected = 12))
        arrancar()

        assertEquals(5, roster().arrivedCount)
        assertEquals(12, roster().expectedCount)
    }

    // MARK: - Codex r4

    @Test
    fun `r4 3 - pedir y confirmar mandan la clase que se ve en pantalla`() = prueba {
        arrancar()
        tocar(ana)
        teclear("07")

        coVerify(exactly = 1) { api.requestCode("r1", "c1") }
        coVerify(exactly = 1) { api.confirmCode("r1", "07", any(), "c1") }
    }

    @Test
    fun `r4 3 - 409 clase cambiada al pedir - el aviso va en SU panel, se refresca la lista y a los 5 s se quita`() = prueba {
        coEvery { api.requestCode("r1", any()) } returns Result.failure(KioskCheckInApi.ClassChanged("x"))
        coEvery { api.roster() } returnsMany listOf(Result.success(lista()), Result.success(lista(people = listOf(bea))))
        arrancar()

        tocar(ana)

        assertEquals(Note.ClassChanged, panel().note)
        assertEquals("Tu clase cambió. Vuelve a tocar tu nombre.", textoDelPanel(panel()))
        assertNull(kiosk.notice.value)
        coVerify(exactly = 2) { api.roster() }
        assertEquals(listOf("r2"), roster().people.map { it.reservationId })

        advanceTimeBy(KioskState.NOTICE_MS + 1)
        assertFalse("r1" in roster().panels)
        assertNull(roster().openPanelId)
    }

    @Test
    fun `r4 3 - 409 clase cambiada al confirmar - aviso en su panel, sin palomita y se refresca`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } returns Result.failure(KioskCheckInApi.ClassChanged("x"))
        arrancar()
        tocar(ana)

        teclear("07")

        assertEquals(Note.ClassChanged, panel().note)
        assertFalse(persona("r1").checkedIn)
        coVerify(exactly = 2) { api.roster() }
    }

    @Test
    fun `r5 3 - el toque lleva la clase del renglon pintado y si ya no coincide se refresca sin pedir nada`() = prueba {
        arrancar()

        tocar(ana.copy(classSessionId = "c-vieja"))

        coVerify(exactly = 0) { api.requestCode(any(), any()) }
        assertNull(roster().openPanelId)
        coVerify(exactly = 2) { api.roster() }
        assertEquals("c1", persona("r1").classSessionId) // la lista pintada lleva su clase en cada renglón
    }

    @Test
    fun `r5 5 - el CLASS_CHANGED tardio de A no borra el Listo de B, aunque el refresco ya traiga otra clase`() = prueba {
        coEvery { api.requestCode("r1", any()) } coAnswers { delay(3_000); Result.failure(KioskCheckInApi.ClassChanged("x")) }
        var llamadas = 0
        // 1: la lista; 2: la que se pide al confirmar Bea; 3: la del CLASS_CHANGED, ya de la clase siguiente.
        coEvery { api.roster() } coAnswers { llamadas++; Result.success(if (llamadas < 3) listaDelServidor() else lista(clase = "c2")) }
        arrancar()
        tocar(ana)
        tocar(bea)
        teclear("07")
        assertEquals(KioskNotice.Arrived("Bea", "Cama 4"), kiosk.notice.value)

        advanceTimeBy(3_001)

        assertEquals(3, llamadas)
        assertEquals(KioskNotice.Arrived("Bea", "Cama 4"), kiosk.notice.value)
        advanceTimeBy(2_000)
        assertNull(kiosk.notice.value) // se va a sus 5 s, no antes
    }

    @Test
    fun `r6 3 - la confirmacion cuyo refresco ya trae la clase siguiente conserva su Listo sus 5 s`() = prueba {
        var llamadas = 0
        coEvery { api.roster() } coAnswers { llamadas++; Result.success(if (llamadas == 1) lista() else lista(clase = "c2")) }
        arrancar()
        tocar(ana); teclear("07")

        assertEquals(2, llamadas)
        assertTrue(roster().panels.isEmpty()) // la clase cambió: los paneles se van
        assertEquals(KioskNotice.Arrived("Ana", "Cama 4"), kiosk.notice.value)
        advanceTimeBy(KioskState.NOTICE_MS - 1)
        assertEquals(KioskNotice.Arrived("Ana", "Cama 4"), kiosk.notice.value)
        advanceTimeBy(2)
        assertNull(kiosk.notice.value)
    }

    @Test
    fun `r5 regresion - una reserva de 2 lugares que confirma pasa de 0 de 3 a 2 de 3 y no se cuenta dos veces`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } coAnswers {
            delay(100) // el SERVIDOR registra; la lista siguiente ya la trae
            servidor += firstArg<String>()
            Result.success(ok())
        }
        arrancar()
        assertEquals("0 de 3 ya llegaron", contadorDeLlegadas(roster()))
        tocar(ana)
        kiosk.onCodeDigit?.invoke("0"); kiosk.onCodeDigit?.invoke("7")
        advanceTimeBy(101)

        assertEquals("2 de 3 ya llegaron", contadorDeLlegadas(roster()))
        coVerify(exactly = 2) { api.roster() } // se pidió la lista en cuanto llegó
        runCurrent()
        assertEquals("2 de 3 ya llegaron", contadorDeLlegadas(roster()))
    }

    @Test
    fun `r5 regresion - ALREADY_CHECKED_IN de alguien sin palomita suma sus lugares una vez`() = prueba {
        coEvery { api.roster() } returnsMany listOf(Result.success(lista(arrived = 0)), Result.success(lista(people = listOf(ana.copy(checkedIn = true), bea), arrived = 2)))
        coEvery { api.requestCode("r1", any()) } coAnswers { delay(50); Result.success(CodeRequest.AlreadyCheckedIn) }
        arrancar()

        tocar(ana)
        advanceTimeBy(51)
        runCurrent()

        assertTrue(persona("r1").checkedIn)
        assertEquals(2, roster().arrivedCount)
    }

    @Test
    fun `r4 5 - las cifras salen enmascaradas`() {
        val p = KioskCodePanelDe("0")
        assertEquals(listOf("●", ""), casillasDelCodigo(p))
        assertEquals(listOf("", ""), casillasDelCodigo(p.copy(digits = "")))
        assertEquals(listOf("●", "●"), casillasDelCodigo(p.copy(digits = "07")))
    }

    private fun KioskCodePanelDe(digits: String) =
        com.avoqado.pos.kiosk.domain.KioskCodePanel("r1", "Ana", Stage.Enter, digits = digits)

    @Test
    fun `r4 5 - Cancelar borra la cifra a medias y al reabrir no queda ninguna`() = prueba {
        arrancar()
        tocar(ana)
        teclear("0")
        assertEquals("0", panel().digits)

        invocar(kiosk.onCodeCancel)
        assertEquals("", panel().digits)

        tocar(ana)
        assertEquals("r1", roster().openPanelId)
        assertEquals("", panel().digits)
        coVerify(exactly = 1) { api.requestCode("r1", any()) } // se reabre, no se pide otro
    }

    @Test
    fun `r4 5 - 60 s sin tocar borran la cifra a medias`() = prueba {
        arrancar()
        tocar(ana)
        teclear("0")

        advanceTimeBy(KioskState.PANEL_IDLE_MS + 1)

        assertNull(roster().openPanelId)
        assertEquals("", panel().digits)
    }

    @Test
    fun `r5 5 - a los 60 s tambien se suelta el codigo guardado sin red y al reabrir no queda Reintentar`() = prueba {
        coEvery { api.confirmCode(any(), any(), any(), any()) } returns Result.failure(IOException())
        arrancar()
        tocar(ana); teclear("07")
        assertEquals(Note.OfflineConfirm, panel().note)

        advanceTimeBy(KioskState.PANEL_IDLE_MS + 1)
        assertFalse("r1" in roster().panels)

        tocar(ana)
        assertEquals(Stage.Enter, panel().stage)
        assertEquals("", panel().digits)
        assertNull(panel().attemptId)
        coVerify(exactly = 2) { api.requestCode("r1", any()) }
    }

    @Test
    fun `r6 2 - ir a Comprar paquete con la confirmacion en vuelo no deja cifras y la respuesta no las restaura`() = prueba {
        coEvery { api.confirmCode("r1", any(), any(), any()) } coAnswers { delay(2_000); Result.failure(IOException()) }
        coEvery { api.packs() } returns Result.success(listOf(KioskCheckInApi.Pack("p1", "10 clases", 150_000, null, 30)))
        arrancar()
        tocar(ana); teclear("07")

        invocar(kiosk.onSeePacks)
        assertTrue(kiosk.content.value is KioskContent.Offer)
        assertEquals("", kiosk.lastRoster!!.panels.getValue("r1").digits)

        advanceTimeBy(2_001) // la confirmación falla sin red con la compra encima
        val p = kiosk.lastRoster!!.panels.getValue("r1")
        assertEquals("", p.digits)
        assertNull(p.attemptId)
    }

    @Test
    fun `r4 5 - cambiar de renglon borra la cifra a medias del panel anterior`() = prueba {
        arrancar()
        tocar(ana)
        teclear("0")

        tocar(bea)

        assertEquals("r2", roster().openPanelId)
        assertEquals("", panel("r1").digits)
    }

    @Test
    fun `r4 6 - una reserva de 2 lugares que ya llego cuenta 2, con los totales del SERVIDOR`() = prueba {
        coEvery { api.roster() } returns Result.success(lista(people = listOf(ana.copy(checkedIn = true), bea), arrived = 2, expected = 3))
        arrancar()

        assertEquals("2 de 3 ya llegaron", contadorDeLlegadas(roster()))
    }

    @Test
    fun `r4 6 - una llegada vieja de la cola se rotula por subir y no suma al total del SERVIDOR`() = prueba {
        dao.insert(
            com.avoqado.pos.reservations.data.PendingReservationActionEntity(
                reservationId = "r1",
                action = KioskTap.ACTION,
                payloadJson = KioskTap.payload("v1", C, 60_000),
            ),
        )
        // El reintentador no la logra subir en este refresco: sigue en la cola.
        coEvery { api.roster() } returns Result.success(lista(arrived = 0, expected = 3))
        arrancar()

        assertTrue(persona("r1").checkedIn)
        assertEquals(setOf("r1"), roster().porSubir)
        assertEquals(0, roster().arrivedCount)
        assertEquals("0 de 3 ya llegaron · 2 por subir", contadorDeLlegadas(roster()))
        dao.rows.clear() // la cola vieja no es de esta prueba (ver nadaEnLaCola)
    }

    @Test
    fun `r4 8 - arrancar sin internet dice Sin conexion, no que el registro se abre antes`() = prueba {
        // La primera consulta que falla se repite al instante (D3, 30-nov); sin red fallan las dos.
        coEvery { api.roster() } returnsMany listOf(Result.failure(IOException()), Result.failure(IOException()), Result.success(lista()))
        arrancar()

        assertEquals(KioskContent.Welcome, kiosk.content.value)
        assertEquals(true, kiosk.sinRed.value)
        assertEquals("Sin conexión. Pide que te registren en el mostrador", textoDeBienvenida(kiosk.sinRed.value))

        advanceTimeBy(15_001)
        assertEquals(false, kiosk.sinRed.value)
        assertTrue(kiosk.content.value is KioskContent.Roster)
    }

    /**
     * D3 (30-nov): al abrir la app la pantalla decía «Sin conexión…» con el SERVIDOR contestando. Antes de la primera
     * respuesta no se sabe nada: ni que no hay red ni que el registro «se abre antes de cada clase».
     */
    @Test
    fun `antes de la primera respuesta dice Cargando, y al apagar el kiosco vuelve a no saber`() = prueba {
        val respuesta = CompletableDeferred<Result<KioskRosterDto?>>()
        coEvery { api.roster() } coAnswers { respuesta.await() }
        arrancar()

        assertEquals(KioskContent.Welcome, kiosk.content.value)
        assertNull(kiosk.sinRed.value)
        assertEquals("Cargando…", textoDeBienvenida(kiosk.sinRed.value))

        respuesta.complete(Result.success(lista()))
        runCurrent()
        assertEquals(false, kiosk.sinRed.value)
        assertTrue(kiosk.content.value is KioskContent.Roster)

        kiosk.setEnabled(false)
        assertNull(kiosk.sinRed.value)
    }

    /**
     * D3 (30-nov), log del SERVIDOR: la primera lista recibió 401 (sesión vencida), la renovación tardó 8.6 s y la lista se
     * cortó a los 10 s del kiosco. La siguiente salió 15 s después: «Sin conexión» con el SERVIDOR contestando.
     */
    @Test
    fun `la primera lista cortada se pide otra vez al instante, sin decir Sin conexion`() = prueba {
        coEvery { api.roster() } returnsMany listOf(Result.failure(InterruptedIOException("timeout")), Result.success(lista()))
        arrancar()

        assertEquals(false, kiosk.sinRed.value)
        assertTrue(kiosk.content.value is KioskContent.Roster)
        coVerify(exactly = 2) { api.roster() }
    }

    /**
     * Codex r8: el reintento recibía un 503 y la bienvenida decía «El registro se abre antes de cada clase», como si no
     * hubiera clase. Una respuesta que no es una lista válida cuenta como falla, igual que la red. Antes del reintento ya
     * pasaba lo mismo con un 503 en la primera petición.
     */
    @Test
    fun `Codex r8 - un 503 en el reintento al abrir dice el aviso de falla, no que el registro se abre antes`() = prueba {
        coEvery { api.roster() } returnsMany listOf(
            Result.failure(InterruptedIOException("timeout")),
            Result.failure(KioskCheckInApi.Rejected(503, "HTTP 503")),
            Result.success(lista()),
        )
        arrancar()

        assertEquals(true, kiosk.sinRed.value)
        assertEquals("Sin conexión. Pide que te registren en el mostrador", textoDeBienvenida(kiosk.sinRed.value))

        advanceTimeBy(15_001)
        assertEquals(false, kiosk.sinRed.value)
        assertTrue(kiosk.content.value is KioskContent.Roster)
    }

    @Test
    fun `Codex r8 - un 503 en la primera peticion tambien se pide otra vez al instante`() = prueba {
        coEvery { api.roster() } returnsMany listOf(Result.failure(KioskCheckInApi.Rejected(503, "HTTP 503")), Result.success(lista()))
        arrancar()

        assertEquals(false, kiosk.sinRed.value)
        assertTrue(kiosk.content.value is KioskContent.Roster)
        coVerify(exactly = 2) { api.roster() }
    }

    @Test
    fun `Codex r8 - con la lista caducada, un 503 dice el aviso de falla`() = prueba {
        coEvery { api.roster() } returnsMany listOf(Result.success(lista().copy(closesInMs = 20_000)), Result.failure(KioskCheckInApi.Rejected(503, "HTTP 503")))
        arrancar()

        advanceTimeBy(20_001)

        assertEquals(KioskContent.Welcome, kiosk.content.value)
        assertEquals(true, kiosk.sinRed.value)
    }

    @Test
    fun `con una respuesta ya recibida, la consulta sin red no se repite al instante`() = prueba {
        coEvery { api.roster() } returnsMany listOf(Result.success(lista()), Result.failure(IOException()), Result.success(lista()))
        arrancar()

        advanceTimeBy(15_001)
        assertEquals(true, kiosk.sinRed.value)
        coVerify(exactly = 2) { api.roster() }
    }

    @Test
    fun `r4 8 - la lista caducada sin red deja Sin conexion`() = prueba {
        coEvery { api.roster() } returnsMany listOf(Result.success(lista().copy(closesInMs = 20_000)), Result.failure(IOException()))
        arrancar()
        assertEquals(false, kiosk.sinRed.value)

        advanceTimeBy(20_001)

        assertEquals(KioskContent.Welcome, kiosk.content.value)
        assertEquals(true, kiosk.sinRed.value)
    }

    @Test
    fun `r5 regresion - al subir un toque de la cola vieja el total lo refleja ya y la lista al dia no lo cuenta dos veces`() = prueba {
        dao.insert(
            com.avoqado.pos.reservations.data.PendingReservationActionEntity(
                reservationId = "r1",
                action = KioskTap.ACTION,
                payloadJson = KioskTap.payload("v1", C, 60_000),
            ),
        )
        coEvery { retrier.drain(KioskTap.ACTION) } coAnswers { dao.rows.clear(); servidor += "r1"; emptyMap() }
        var llamadas = 0
        coEvery { api.roster() } coAnswers {
            llamadas++
            if (llamadas == 1) Result.success(lista(arrived = 0)) else { delay(1_000); Result.success(listaDelServidor()) }
        }
        arrancar()

        assertTrue(roster().porSubir.isEmpty())
        assertEquals("2 de 3 ya llegaron", contadorDeLlegadas(roster()))
        assertEquals(2, llamadas) // se pidió la lista en cuanto subió

        advanceTimeBy(1_001)
        assertEquals("2 de 3 ya llegaron", contadorDeLlegadas(roster()))
    }
}
