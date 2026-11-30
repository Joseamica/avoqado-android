package com.avoqado.pos.kiosk

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.kiosk.data.KioskCheckInApi
import com.avoqado.pos.kiosk.data.KioskCheckInApi.CoachClock
import com.avoqado.pos.kiosk.data.PackCheckout
import com.avoqado.pos.kiosk.data.PackCheckoutStatus
import com.avoqado.pos.kiosk.data.PackStatus
import com.avoqado.pos.kiosk.domain.CoachAviso
import com.avoqado.pos.kiosk.domain.CoachResultado
import com.avoqado.pos.kiosk.domain.KioskContent
import com.avoqado.pos.kiosk.domain.KioskDriver
import com.avoqado.pos.kiosk.domain.KioskPack
import com.avoqado.pos.kiosk.domain.KioskPrint
import com.avoqado.pos.kiosk.domain.KioskPurchase
import com.avoqado.pos.kiosk.domain.KioskPurchaseItem
import com.avoqado.pos.kiosk.domain.KioskState
import com.avoqado.pos.kiosk.domain.esGris
import com.avoqado.pos.kiosk.domain.textoDeImpresion
import com.avoqado.pos.kiosk.domain.textoDelCoach
import com.avoqado.pos.kiosk.domain.tickerOwnsScreen
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.PrinterService.PrintOutcome
import com.avoqado.pos.reservations.data.ReservationActionsRetrier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * El botón «Coach» (contratos §1, diseño r4: un solo paso) y la «Compra confirmada» con su recibo (contratos §2, r3/r4 D4).
 * Lo que manda es lo que contesta el SERVIDOR; el aparato sólo cuida el PIN, los relojes y que el papel sea de lo que se ve.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KioskCoachYCompraTest {

    private val dispatcher = StandardTestDispatcher()

    @get:Rule
    val mainRule = MainDispatcherRule(dispatcher)

    private val api = mockk<KioskCheckInApi>().also {
        coEvery { it.roster() } returns Result.success(null)
    }
    private val dates = mockk<VenueDateTimeFormatter>(relaxed = true).also {
        every { it.toZonedDateTime(any<String>()) } returns ZonedDateTime.of(2026, 11, 30, 6, 2, 0, 0, ZoneId.of("America/Mexico_City"))
        every { it.formatDate(any<String>()) } returns "30 de dic, 2026"
        every { it.formatDateTime(any<String>()) } returns "30 de nov, 2026, 18:02"
    }
    private val printer = mockk<PrinterService>().also {
        coEvery { it.tieneIntegrada() } returns true
    }
    private val retrier = mockk<ReservationActionsRetrier>().also { coEvery { it.drain(any()) } returns emptyMap() }

    // Perezoso: KioskState toma Dispatchers.Main al construirse, y la regla lo cambia hasta que empieza la prueba.
    private val kiosk by lazy { KioskState() }

    private fun prueba(cuerpo: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try {
            cuerpo()
        } finally {
            kiosk.setEnabled(false)
            runCurrent()
        }
    }

    private fun TestScope.arrancar() {
        KioskDriver(kiosk, dates, api, FakeReservationDao(), retrier, printer).apply {
            mono = { testScheduler.currentTime * 1_000_000 }
            io = dispatcher
            attach()
        }
        kiosk.setEnabled(true)
        runCurrent()
    }

    private fun TestScope.invocar(cb: (() -> Unit)?) {
        cb?.invoke()
        runCurrent()
    }

    private fun TestScope.pin(digitos: String) {
        digitos.forEach { kiosk.onCoachDigit?.invoke(it.toString()) }
        runCurrent()
    }

    private fun coach() = kiosk.content.value as KioskContent.Coach

    private fun ok(result: CoachResultado = CoachResultado.CLOCKED_IN) =
        Result.success(CoachClock(result, "Ana", "2026-11-30T12:02:00.000Z", null))

    // MARK: - Coach

    @Test
    fun `Registrar borra el PIN del estado antes de que conteste el SERVIDOR`() = prueba {
        val respuesta = CompletableDeferred<Result<CoachClock>>()
        coEvery { api.coachClock(any(), any()) } coAnswers { respuesta.await() }
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        assertEquals("1234", coach().pin)
        assertTrue(coach().canRegister)

        invocar(kiosk.onCoachRegister)

        assertEquals("", coach().pin)
        assertTrue(coach().sending)
        respuesta.complete(ok())
        runCurrent()
        assertEquals(CoachAviso.Hecho(CoachResultado.CLOCKED_IN, "Ana", "6:02"), coach().aviso)
        assertEquals("✅ Entrada registrada · Ana · 6:02", textoDelCoach(coach().aviso!!))
    }

    @Test
    fun `con 3 digitos no se puede registrar y el PIN no pasa de 10`() = prueba {
        coEvery { api.coachClock(any(), any()) } returns ok()
        arrancar()
        invocar(kiosk.onCoach)
        pin("123")
        assertFalse(coach().canRegister)
        invocar(kiosk.onCoachRegister)
        coVerify(exactly = 0) { api.coachClock(any(), any()) }

        pin("456789012345")
        assertEquals("1234567890", coach().pin)
    }

    @Test
    fun `respuesta perdida - UN reintento con el mismo PIN y el mismo actionId`() = prueba {
        val ids = mutableListOf<String>()
        val pines = mutableListOf<String>()
        coEvery { api.coachClock(capture(pines), capture(ids)) } returns Result.failure(SocketTimeoutException()) andThen ok(CoachResultado.CLOCKED_OUT)
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)

        assertEquals(listOf("1234", "1234"), pines)
        assertEquals(2, ids.size)
        assertEquals(ids[0], ids[1])
        assertEquals("✅ Salida registrada · Ana · 6:02", textoDelCoach(coach().aviso!!))
    }

    @Test
    fun `dos respuestas perdidas - No supimos si quedo, en gris y sin tercer intento`() = prueba {
        coEvery { api.coachClock(any(), any()) } returns Result.failure(SocketTimeoutException())
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)

        coVerify(exactly = 2) { api.coachClock(any(), any()) }
        assertEquals(CoachAviso.NoSupimos, coach().aviso)
        assertTrue(coach().aviso!!.esGris())
        assertFalse(coach().sending)
    }

    @Test
    fun `sin red - Sin conexion en gris, nunca rojo`() = prueba {
        coEvery { api.coachClock(any(), any()) } returns Result.failure(ConnectException())
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)

        assertEquals(CoachAviso.SinConexion, coach().aviso)
        assertTrue(coach().aviso!!.esGris())
        assertEquals(
            "Sin conexión. Registra tu entrada en el mostrador cuando vuelva el internet",
            textoDelCoach(coach().aviso!!),
        )
    }

    @Test
    fun `tres PIN malos seguidos - 30 s de espera con cuenta regresiva, el teclado no acepta nada`() = prueba {
        coEvery { api.coachClock(any(), any()) } returns Result.failure(KioskCheckInApi.WrongPin())
        arrancar()
        invocar(kiosk.onCoach)
        repeat(2) {
            pin("1111")
            invocar(kiosk.onCoachRegister)
            assertEquals(CoachAviso.PinIncorrecto, coach().aviso)
            assertEquals("PIN incorrecto", textoDelCoach(coach().aviso!!))
        }
        pin("1111")
        invocar(kiosk.onCoachRegister)
        assertEquals(CoachAviso.Espera(30, delServidor = false), coach().aviso)
        assertEquals("PIN incorrecto. Espera 30 s", textoDelCoach(coach().aviso!!))

        pin("2")
        assertEquals("", coach().pin)
        advanceTimeBy(10_001)
        assertEquals(CoachAviso.Espera(20, delServidor = false), coach().aviso)

        // Cerrar y volver a abrir no se salta la espera.
        invocar(kiosk.onCoachCancel)
        invocar(kiosk.onCoach)
        assertEquals(CoachAviso.Espera(20, delServidor = false), coach().aviso)

        advanceTimeBy(20_000)
        assertNull(coach().aviso)
        pin("2")
        assertEquals("2", coach().pin)
        coVerify(exactly = 3) { api.coachClock(any(), any()) }
    }

    @Test
    fun `429 - Demasiados intentos con los segundos del SERVIDOR, y PHOTO_REQUIRED con su mensaje`() = prueba {
        coEvery { api.coachClock(any(), any()) } returns Result.failure(KioskCheckInApi.TooManyPins(45)) andThen
            Result.failure(KioskCheckInApi.PhotoRequired("Tu negocio pide foto al checar: hazlo en el mostrador"))
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)
        assertEquals("Demasiados intentos. Espera 45 s", textoDelCoach(coach().aviso!!))

        advanceTimeBy(30_001)
        // Una espera larga del SERVIDOR no tapa la lista de las alumnas: el panel se cierra a los 30 s.
        assertTrue(kiosk.content.value is KioskContent.Welcome)
        advanceTimeBy(15_000)

        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)
        assertEquals("Tu negocio pide foto al checar: hazlo en el mostrador", textoDelCoach(coach().aviso!!))
        assertFalse(coach().aviso!!.esGris())
    }

    @Test
    fun `el PIN a medio escribir se borra a los 10 s y el panel se cierra a los 30 s sin toques`() = prueba {
        arrancar()
        invocar(kiosk.onCoach)
        pin("12")

        advanceTimeBy(9_999)
        assertEquals("12", coach().pin)
        advanceTimeBy(2)
        assertEquals("", coach().pin)

        // Borrarlo solo no es un toque: el panel se cierra a los 30 s del último toque, no 30 s después.
        advanceTimeBy(19_998)
        assertTrue(kiosk.content.value is KioskContent.Coach)
        advanceTimeBy(2)
        assertEquals(KioskContent.Welcome, kiosk.content.value)
    }

    @Test
    fun `el resultado se ve 6 s y regresa a la lista - Cancelar tambien regresa`() = prueba {
        coEvery { api.coachClock(any(), any()) } returns ok(CoachResultado.STALE_CLOSED)
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)
        assertEquals(
            "Tu entrada de ayer quedó cerrada como salida olvidada. Para entrar hoy, vuelve a poner tu PIN",
            textoDelCoach(coach().aviso!!),
        )
        advanceTimeBy(5_999)
        assertTrue(kiosk.content.value is KioskContent.Coach)
        advanceTimeBy(2)
        assertEquals(KioskContent.Welcome, kiosk.content.value)

        invocar(kiosk.onCoach)
        pin("98")
        invocar(kiosk.onCoachCancel)
        assertEquals(KioskContent.Welcome, kiosk.content.value)
    }

    /**
     * Codex código r1 #1: tras «No supimos», la coach sigue la instrucción y vuelve a poner su PIN. Con un `actionId` nuevo el
     * SERVIDOR decidía otra vez y la entrada que sí había quedado se volvía salida. Ahora reusa el pendiente (hasta 2 min).
     */
    @Test
    fun `r1 1 - tras No supimos, volver a poner el PIN reusa el actionId pendiente`() = prueba {
        val ids = mutableListOf<String>()
        coEvery { api.coachClock(any(), capture(ids)) } returns Result.failure(SocketTimeoutException()) andThen
            Result.failure(SocketTimeoutException()) andThen ok(CoachResultado.CLOCKED_IN) andThen ok(CoachResultado.CLOCKED_OUT)
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)
        assertEquals("No supimos si quedó. Vuelve a poner tu PIN y te decimos cómo quedó", textoDelCoach(coach().aviso!!))

        advanceTimeBy(60_000)
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)
        assertEquals("el reintento a mano lleva el actionId pendiente", ids[0], ids[2])
        assertEquals(CoachResultado.CLOCKED_IN, (coach().aviso as CoachAviso.Hecho).resultado)
    }

    /**
     * Codex código r2 #1: COACH A pierde su respuesta → COACH B checa en la misma D3 → COACH A vuelve antes de 2 min. Si el
     * pendiente se borraba con el toque de B (o con un PIN mal tecleado), A registraba su salida. Vive los 2 min completos.
     */
    @Test
    fun `r2 1 - el actionId pendiente vive los 2 min completos - otra coach o un PIN malo no lo borran`() = prueba {
        val ids = mutableListOf<String>()
        coEvery { api.coachClock(any(), capture(ids)) } returns Result.failure(SocketTimeoutException()) andThen
            Result.failure(SocketTimeoutException()) andThen ok() andThen Result.failure(KioskCheckInApi.WrongPin()) andThen ok()
        arrancar()
        invocar(kiosk.onCoach)
        pin("1111")
        invocar(kiosk.onCoachRegister) // A: «No supimos» (ids 0 y 1)

        advanceTimeBy(20_000)
        invocar(kiosk.onCoach)
        pin("2222")
        invocar(kiosk.onCoachRegister) // B: entra (id 2)
        advanceTimeBy(6_001)
        invocar(kiosk.onCoach)
        pin("9999")
        invocar(kiosk.onCoachRegister) // PIN malo (id 3)
        pin("1111")
        invocar(kiosk.onCoachRegister) // A otra vez (id 4)

        assertEquals(listOf(ids[0], ids[0], ids[0]), listOf(ids[2], ids[3], ids[4]))
    }

    /**
     * Codex código r3 #25: COACH A pierde su respuesta → vuelve y recibe su entrada guardada (`replayed`) → quiere su salida
     * dentro de los 2 min. Con la llave todavía puesta, el SERVIDOR le contestaba otra vez la entrada. Ya supo cómo terminó:
     * se suelta la llave. Una respuesta NUEVA (de otra persona) no la suelta.
     */
    @Test
    fun `r3 25 - una respuesta replayed suelta el actionId pendiente, una nueva no`() = prueba {
        val ids = mutableListOf<String>()
        coEvery { api.coachClock(any(), capture(ids)) } returns Result.failure(SocketTimeoutException()) andThen
            Result.failure(SocketTimeoutException()) andThen ok() andThen
            Result.success(CoachClock(CoachResultado.CLOCKED_IN, "Ana", "2026-11-30T12:02:00.000Z", null, replayed = true)) andThen
            ok(CoachResultado.CLOCKED_OUT)
        arrancar()
        invocar(kiosk.onCoach)
        pin("1111")
        invocar(kiosk.onCoachRegister) // A: «No supimos» (ids 0 y 1)

        advanceTimeBy(20_000)
        invocar(kiosk.onCoach)
        pin("2222")
        invocar(kiosk.onCoachRegister) // B: respuesta nueva (id 2): la llave sigue
        advanceTimeBy(6_001)
        invocar(kiosk.onCoach)
        pin("1111")
        invocar(kiosk.onCoachRegister) // A: su entrada guardada, replayed (id 3)
        advanceTimeBy(6_001)
        invocar(kiosk.onCoach)
        pin("1111")
        invocar(kiosk.onCoachRegister) // A: su salida (id 4)

        assertEquals(listOf(ids[0], ids[0]), listOf(ids[2], ids[3]))
        assertNotEquals("ya supo cómo terminó: su siguiente toque es otro", ids[0], ids[4])
    }

    @Test
    fun `r2 1 - un segundo No supimos no reemplaza ni alarga el pendiente`() = prueba {
        val ids = mutableListOf<String>()
        coEvery { api.coachClock(any(), capture(ids)) } returns Result.failure(SocketTimeoutException()) andThen
            Result.failure(SocketTimeoutException()) andThen Result.failure(SocketTimeoutException()) andThen
            Result.failure(SocketTimeoutException()) andThen ok()
        arrancar()
        invocar(kiosk.onCoach)
        pin("1111")
        invocar(kiosk.onCoachRegister) // t = 0: «No supimos» (ids 0 y 1)

        advanceTimeBy(90_000)
        invocar(kiosk.onCoach)
        pin("1111")
        invocar(kiosk.onCoachRegister) // t = 90 s: otro «No supimos» con el mismo (ids 2 y 3)
        assertEquals(ids[0], ids[2])

        advanceTimeBy(40_000)
        invocar(kiosk.onCoach)
        pin("1111")
        invocar(kiosk.onCoachRegister) // t = 130 s: vencido desde el primero ⇒ uno nuevo (id 4)
        assertNotEquals(ids[0], ids[4])
    }

    @Test
    fun `r1 1 - pasados 2 min el actionId pendiente se olvida`() = prueba {
        val ids = mutableListOf<String>()
        coEvery { api.coachClock(any(), capture(ids)) } returns Result.failure(SocketTimeoutException()) andThen
            Result.failure(SocketTimeoutException()) andThen ok()
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)

        advanceTimeBy(120_001)
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)
        assertNotEquals(ids[0], ids[2])
    }

    /** Codex código r1 #17: «Compra confirmada» se pintaba hasta que la integrada contestara si existe. */
    @Test
    fun `r1 17 - Compra confirmada se pinta sin esperar a la integrada, aunque no conteste`() = prueba {
        coEvery { printer.tieneIntegrada() } coAnswers { awaitCancellation() }
        arrancar()
        pagar(compra)

        val p = kiosk.content.value as KioskContent.Purchased
        assertFalse("sin saber si hay integrada no se ofrece Imprimir", p.canPrint)
    }

    /** Codex código r2 #17: si se sabe que hay integrada DESPUÉS de pintar la compra, el botón aparece sin alargar los 20 s. */
    @Test
    fun `r2 17 - si la integrada se confirma despues de pintar la compra, aparece Imprimir`() = prueba {
        coEvery { printer.tieneIntegrada() } coAnswers { kotlinx.coroutines.delay(3_000); true }
        arrancar()
        pagar(compra)
        assertFalse((kiosk.content.value as KioskContent.Purchased).canPrint)

        advanceTimeBy(3_001)
        assertTrue("ya se sabe: sale Imprimir", (kiosk.content.value as KioskContent.Purchased).canPrint)
        advanceTimeBy(17_000)
        assertEquals("los 20 s no se alargan", KioskContent.Welcome, kiosk.content.value)
    }

    /**
     * Codex código r3 #17: el kiosco arrancó con el servicio de Sunmi lento y la primera pregunta dijo que no (o no contestó).
     * Ese «no» se guardaba para siempre y la compra salía sin [Imprimir recibo]. Ahora cada compra vuelve a preguntar.
     */
    @Test
    fun `r3 17 - si al prender dijo que no, la compra vuelve a preguntar y aparece Imprimir`() = prueba {
        coEvery { printer.tieneIntegrada() } returnsMany listOf(false, true)
        arrancar()
        pagar(compra)

        assertTrue((kiosk.content.value as KioskContent.Purchased).canPrint)
    }

    @Test
    fun `r3 17 - si al prender no contesto, la compra vuelve a preguntar y aparece Imprimir`() = prueba {
        coEvery { printer.tieneIntegrada() } coAnswers { awaitCancellation() } coAndThen { true }
        arrancar()
        advanceTimeBy(6_000)
        pagar(compra)

        assertTrue((kiosk.content.value as KioskContent.Purchased).canPrint)
    }

    @Test
    fun `r1 17 - la pantalla vence a los 20 s aunque la integrada no termine`() = prueba {
        coEvery { printer.printKioskPurchaseReceipt(any(), any()) } coAnswers { awaitCancellation() }
        arrancar()
        pagar(compra)
        advanceTimeBy(5_000)
        invocar(kiosk.onPrintReceipt)

        advanceTimeBy(15_001)
        assertEquals(KioskContent.Welcome, kiosk.content.value)
    }

    @Test
    fun `r1 5 - entrada abierta de otro dia sin cierre automatico - al mostrador, sin escribir`() = prueba {
        coEvery { api.coachClock(any(), any()) } returns ok(CoachResultado.STALE_OPEN)
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)

        assertEquals("Tienes una entrada abierta de otro día: ciérrala en el mostrador", textoDelCoach(coach().aviso!!))
        advanceTimeBy(6_001)
        assertEquals(KioskContent.Welcome, kiosk.content.value)
    }

    @Test
    fun `el panel Coach no es del reloj, ni la compra confirmada`() {
        assertFalse(tickerOwnsScreen(KioskContent.Coach()))
        assertFalse(tickerOwnsScreen(KioskContent.Purchased(pack)))
        assertEquals(
            "✅ Salida registrada · terminó tu descanso",
            textoDelCoach(CoachAviso.Hecho(CoachResultado.CLOCKED_OUT_FROM_BREAK, "Ana", "6:02")),
        )
    }

    // MARK: - Compra confirmada y su recibo

    private val pack = KioskPack("p1", "Premium 20", 590_000, null, 30)
    private val compra = KioskPurchase(
        ref = "A1B2C3D4",
        packName = "Premium 20",
        items = listOf(KioskPurchaseItem("Clase de yoga", 20, false), KioskPurchaseItem("Spinning", 0, true)),
        amountPaidCents = 590_000,
        currency = "MXN",
        expiresAt = "2026-12-30T06:00:00.000Z",
        purchasedAt = "2026-11-30T18:02:00.000Z",
        venueName = "Estudio",
    )

    private fun TestScope.pagar(purchase: KioskPurchase?) {
        coEvery { api.packCheckout(any(), any(), any(), any()) } returns Result.success(PackCheckout("https://pay/x", "cs_1", null))
        coEvery { api.packCheckoutStatus("cs_1") } returns Result.success(PackCheckoutStatus(PackStatus.PAID, purchase))
        kiosk.show(KioskContent.Identify(country = com.avoqado.pos.designsystem.components.Countries.pinned.first(), national = "5512345678", forPack = pack))
        invocar(kiosk.onSearch)
    }

    @Test
    fun `PAID con purchase pinta Compra confirmada con folio, vigencia y Imprimir si hay integrada`() = prueba {
        arrancar()
        pagar(compra)

        val p = kiosk.content.value as KioskContent.Purchased
        assertEquals(compra, p.purchase)
        assertEquals("Vigencia: hasta el 30 de dic, 2026", p.vigencia)
        assertTrue(p.canPrint)
    }

    @Test
    fun `PAID sin purchase (SERVIDOR viejo) sigue siendo compra, sin Imprimir`() = prueba {
        arrancar()
        pagar(null)

        val p = kiosk.content.value as KioskContent.Purchased
        assertNull(p.purchase)
        assertFalse(p.canPrint)
        assertEquals("Vigencia: 30 días", p.vigencia)
    }

    @Test
    fun `Compra confirmada dura 20 s y Imprimir no la alarga - Se mando a imprimir`() = prueba {
        coEvery { printer.printKioskPurchaseReceipt(any(), any()) } returns PrintOutcome.Printed(1)
        arrancar()
        pagar(compra)

        advanceTimeBy(15_000)
        invocar(kiosk.onPrintReceipt)
        val p = kiosk.content.value as KioskContent.Purchased
        assertEquals(KioskPrint.Sent, p.printing)
        assertEquals("Se mandó a imprimir", textoDeImpresion(p.printing!!))

        advanceTimeBy(4_999)
        assertTrue(kiosk.content.value is KioskContent.Purchased)
        advanceTimeBy(2)
        assertEquals(KioskContent.Welcome, kiosk.content.value)
    }

    @Test
    fun `sin papel o falla - No se pudo imprimir, tu recibo esta en tu celular`() = prueba {
        coEvery { printer.printKioskPurchaseReceipt(any(), any()) } returns PrintOutcome.OutOfPaper
        arrancar()
        pagar(compra)
        invocar(kiosk.onPrintReceipt)

        val p = kiosk.content.value as KioskContent.Purchased
        assertEquals(KioskPrint.Failed, p.printing)
        assertEquals("No se pudo imprimir. Tu recibo está en tu celular", textoDeImpresion(p.printing!!))
    }

    @Test
    fun `la guarda del primer byte pregunta por el folio a la vista - otra pantalla y no sale nada`() = prueba {
        var guarda: (() -> Boolean)? = null
        val termina = CompletableDeferred<PrintOutcome>()
        coEvery { printer.printKioskPurchaseReceipt(any(), any()) } coAnswers {
            guarda = secondArg()
            termina.await()
        }
        arrancar()
        pagar(compra)
        invocar(kiosk.onPrintReceipt)
        assertEquals(KioskPrint.Sending, (kiosk.content.value as KioskContent.Purchased).printing)
        // Mientras se manda, otro toque no encola otra impresión.
        invocar(kiosk.onPrintReceipt)
        coVerify(exactly = 1) { printer.printKioskPurchaseReceipt(any(), any()) }

        assertTrue("con su compra a la vista sí imprime", guarda!!())
        kiosk.show(KioskContent.Purchased(pack, compra.copy(ref = "ZZZZ9999"), canPrint = true))
        assertFalse("otra compra: no", guarda!!())
        invocar(kiosk.onRestart)
        assertFalse("ya no hay compra a la vista: no", guarda!!())

        termina.complete(PrintOutcome.Failed("La compra ya no está a la vista"))
        runCurrent()
        assertEquals(KioskContent.Welcome, kiosk.content.value)
    }

    /** Codex código r1 #14 y #15: la zona de la sucursal que cobró y el total de clases del SERVIDOR. */
    @Test
    fun `r1 14 15 - la vigencia va en la zona de la compra y el recibo lleva el total de clases`() = prueba {
        var recibo: com.avoqado.pos.printing.data.ReciboDeCompraDelKiosco? = null
        coEvery { printer.printKioskPurchaseReceipt(any(), any()) } coAnswers { recibo = firstArg(); PrintOutcome.Printed(1) }
        arrancar()
        pagar(compra.copy(timeZone = "America/Tijuana", expiresAt = "2026-12-02T06:30:00Z", totalClasses = 51, unlimited = false))

        val p = kiosk.content.value as KioskContent.Purchased
        assertTrue(p.vigencia, p.vigencia.startsWith("Vigencia: hasta el 1 de dic"))
        invocar(kiosk.onPrintReceipt)
        assertEquals("51 clases", recibo!!.renglones.last())
        assertTrue(recibo!!.fecha, recibo!!.fecha.startsWith("30 de nov"))
    }

    @Test
    fun `el recibo lleva Ilimitado, total con moneda y folio, sin nombre ni correo`() = prueba {
        var recibo: com.avoqado.pos.printing.data.ReciboDeCompraDelKiosco? = null
        coEvery { printer.printKioskPurchaseReceipt(any(), any()) } coAnswers { recibo = firstArg(); PrintOutcome.Printed(1) }
        arrancar()
        pagar(compra)
        invocar(kiosk.onPrintReceipt)

        val r = recibo!!
        assertEquals("Estudio", r.negocio)
        assertEquals(listOf("20 x Clase de yoga", "Spinning · Ilimitado"), r.renglones)
        assertEquals("$5,900.00 MXN", r.total)
        assertEquals("A1B2C3D4", r.folio)
        assertEquals("30 de nov, 2026, 18:02", r.fecha)
        assertEquals("Vigencia: hasta el 30 de dic, 2026", r.vigencia)
    }
}
