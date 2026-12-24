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
        every { it.sesion() } returns (1L to "v1")
    }
    private val dates = mockk<VenueDateTimeFormatter>(relaxed = true).also {
        every { it.toZonedDateTime(any<String>()) } returns ZonedDateTime.of(2026, 11, 30, 6, 2, 0, 0, ZoneId.of("America/Mexico_City"))
        every { it.formatDate(any<String>()) } returns "30 de dic, 2026"
        every { it.formatDateTime(any<String>()) } returns "30 de nov, 2026, 18:02"
    }
    private val printer = mockk<PrinterService>().also {
        coEvery { it.tieneIntegrada() } returns true
    }

    // Perezoso: KioskState toma Dispatchers.Main al construirse, y la regla lo cambia hasta que empieza la prueba.
    private val kiosk by lazy { KioskState() }

    /** El aparato es de los que traen impresora integrada (por su modelo). */
    private var modeloConIntegrada = true

    private fun prueba(cuerpo: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try {
            cuerpo()
        } finally {
            kiosk.setEnabled(false)
            runCurrent()
        }
    }

    private fun TestScope.arrancar() {
        KioskDriver(kiosk, dates, api, printer).apply {
            mono = { testScheduler.currentTime * 1_000_000 }
            conIntegrada = { modeloConIntegrada }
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
        coEvery { api.coachClock(any(), any(), any()) } coAnswers { respuesta.await() }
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
        assertEquals(CoachAviso.Hecho(CoachResultado.CLOCKED_IN, "Ana", "6:02 a. m."), coach().aviso)
        assertEquals("✅ Entrada registrada · Ana · 6:02 a. m.", textoDelCoach(coach().aviso!!))
    }

    /** D3 (30-nov): a las 23:44 el aviso decía «11:44» y no se sabía si era de día o de noche. */
    @Test
    fun `la hora del aviso dice am o pm, en la hora del negocio`() = prueba {
        coEvery { api.coachClock(any(), any(), any()) } returns ok()
        arrancar()
        for ((h, m, esperada) in listOf(Triple(23, 44, "11:44 p. m."), Triple(0, 5, "12:05 a. m."), Triple(12, 0, "12:00 p. m."))) {
            every { dates.toZonedDateTime(any<String>()) } returns ZonedDateTime.of(2026, 11, 30, h, m, 0, 0, ZoneId.of("America/Mexico_City"))
            invocar(kiosk.onCoach)
            pin("1234")
            invocar(kiosk.onCoachRegister)
            assertEquals("✅ Entrada registrada · Ana · $esperada", textoDelCoach(coach().aviso!!))
            invocar(kiosk.onCoachDone)
        }
    }

    @Test
    fun `con 3 digitos no se puede registrar y el PIN no pasa de 10`() = prueba {
        coEvery { api.coachClock(any(), any(), any()) } returns ok()
        arrancar()
        invocar(kiosk.onCoach)
        pin("123")
        assertFalse(coach().canRegister)
        invocar(kiosk.onCoachRegister)
        coVerify(exactly = 0) { api.coachClock(any(), any(), any()) }

        pin("456789012345")
        assertEquals("1234567890", coach().pin)
    }

    @Test
    fun `respuesta perdida - UN reintento con el mismo PIN y el mismo actionId`() = prueba {
        val ids = mutableListOf<String>()
        val pines = mutableListOf<String>()
        coEvery { api.coachClock(capture(pines), capture(ids), any()) } returns Result.failure(SocketTimeoutException()) andThen ok(CoachResultado.CLOCKED_OUT)
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)

        assertEquals(listOf("1234", "1234"), pines)
        assertEquals(2, ids.size)
        assertEquals(ids[0], ids[1])
        // Codex código r6 #35: las dos con la sesión del toque.
        coVerify(exactly = 2) { api.coachClock("1234", any(), 1L to "v1") }
        assertEquals("✅ Salida registrada · Ana · 6:02 a. m.", textoDelCoach(coach().aviso!!))
    }

    @Test
    fun `dos respuestas perdidas - No supimos si quedo, en gris y sin tercer intento`() = prueba {
        coEvery { api.coachClock(any(), any(), any()) } returns Result.failure(SocketTimeoutException())
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)

        coVerify(exactly = 2) { api.coachClock(any(), any(), any()) }
        assertEquals(CoachAviso.NoSupimos, coach().aviso)
        assertTrue(coach().aviso!!.esGris())
        assertFalse(coach().sending)
    }

    @Test
    fun `sin red - Sin conexion en gris, nunca rojo`() = prueba {
        coEvery { api.coachClock(any(), any(), any()) } returns Result.failure(ConnectException())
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
        coEvery { api.coachClock(any(), any(), any()) } returns Result.failure(KioskCheckInApi.WrongPin())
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
        coVerify(exactly = 3) { api.coachClock(any(), any(), any()) }
    }

    @Test
    fun `429 - Demasiados intentos manda al mostrador sin cuenta regresiva, y PHOTO_REQUIRED con su mensaje`() = prueba {
        coEvery { api.coachClock(any(), any(), any()) } returns Result.failure(KioskCheckInApi.TooManyPins(45)) andThen
            Result.failure(KioskCheckInApi.PhotoRequired("Tu negocio pide foto al checar: hazlo en el mostrador"))
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)
        // Codex r7 #30, founder «A»: sin cuenta regresiva, para que la coach no vuelva con su PIN a los 5 min y registre una salida.
        assertEquals("Demasiados intentos. Revisa tu checada en el mostrador", textoDelCoach(coach().aviso!!))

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
        coEvery { api.coachClock(any(), any(), any()) } returns ok(CoachResultado.STALE_CLOSED)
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
     * Dirección nueva (correcciones r4): la D3 ya no guarda un `actionId` pendiente. Cada «Registrar» lleva el suyo (sólo el
     * reintento automático del mismo toque lo repite); que volver a poner el PIN no invierta nada lo cuida el SERVIDOR (checada
     * repetida en 5 min ⇒ contesta lo que ya quedó).
     */
    @Test
    fun `r4 - tras No supimos, volver a poner el PIN es un toque nuevo con su propio actionId`() = prueba {
        val ids = mutableListOf<String>()
        coEvery { api.coachClock(any(), capture(ids), any()) } returns Result.failure(SocketTimeoutException()) andThen
            Result.failure(SocketTimeoutException()) andThen ok()
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)
        assertEquals("No supimos si quedó. Vuelve a poner tu PIN ahora y te decimos cómo quedó", textoDelCoach(coach().aviso!!))
        assertEquals("el reintento automático repite el suyo", ids[0], ids[1])

        pin("1234")
        invocar(kiosk.onCoachRegister)
        assertNotEquals(ids[0], ids[2])
    }

    /** Codex código r4 #30: un 502/503/504 no dice que no: la checada pudo quedar. */
    @Test
    fun `r4 30 - 502 503 504 son No supimos, no un rechazo`() = prueba {
        coEvery { api.coachClock(any(), any(), any()) } returns Result.failure(KioskCheckInApi.Rejected(503, "HTTP 503"))
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)

        assertEquals(CoachAviso.NoSupimos, coach().aviso)
        assertTrue(coach().aviso!!.esGris())
    }

    /**
     * Correcciones r5 #35: COACH toca «Registrar» → se pierde la respuesta → mientras tanto la D3 cambió de sesión o de
     * sucursal. El reintento automático saldría con la sesión nueva: no se reintenta y se dice «No supimos si quedó…».
     */
    @Test
    fun `r5 35 - si la sesion o la sucursal cambiaron, no se reintenta y se dice No supimos`() = prueba {
        every { api.sesion() } returns (1L to "v1") andThen (2L to "v2")
        coEvery { api.coachClock(any(), any(), any()) } returns Result.failure(SocketTimeoutException())
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)

        coVerify(exactly = 1) { api.coachClock("1234", any(), 1L to "v1") }
        coVerify(exactly = 0) { api.coachClock(any(), any(), 2L to "v2") }
        assertEquals(CoachAviso.NoSupimos, coach().aviso)
    }

    /** Correcciones r5 #17: [Imprimir recibo] sale por el modelo del aparato, sin preguntarle al servicio de la impresora. */
    @Test
    fun `r5 17 - Imprimir sale por el modelo, sin preguntarle al servicio de la impresora`() = prueba {
        coEvery { printer.tieneIntegrada() } coAnswers { awaitCancellation() }
        arrancar()
        pagar(compra)

        assertTrue((kiosk.content.value as KioskContent.Purchased).canPrint)
        coVerify(exactly = 0) { printer.tieneIntegrada() }
    }

    @Test
    fun `r5 17 - un aparato sin integrada no ofrece Imprimir`() = prueba {
        modeloConIntegrada = false
        arrancar()
        pagar(compra)

        assertFalse((kiosk.content.value as KioskContent.Purchased).canPrint)
    }

    @Test
    fun `r5 17 - que aparatos traen integrada`() {
        assertTrue(com.avoqado.pos.kiosk.domain.traeImpresoraIntegrada("SUNMI", "D3"))
        assertTrue(com.avoqado.pos.kiosk.domain.traeImpresoraIntegrada("sunmi", " d3 "))
        assertFalse("la T3 Pro no trae cabezal", com.avoqado.pos.kiosk.domain.traeImpresoraIntegrada("SUNMI", "T3 PRO"))
        assertFalse("WINDOWS", com.avoqado.pos.kiosk.domain.traeImpresoraIntegrada("Avoqado", "Windows 11"))
        assertFalse(com.avoqado.pos.kiosk.domain.traeImpresoraIntegrada(null, null))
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
        coEvery { api.coachClock(any(), any(), any()) } returns ok(CoachResultado.STALE_OPEN)
        arrancar()
        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)

        assertEquals("Tienes una entrada abierta de otro día: ciérrala en el mostrador", textoDelCoach(coach().aviso!!))
        advanceTimeBy(6_001)
        assertEquals(KioskContent.Welcome, kiosk.content.value)
    }

    /**
     * Codex código r7 #39: COACH A toca «Registrar» → la D3 cambia de sucursal y vuelve a la bienvenida → COACH B toca
     * «Registrar» → llega primero la respuesta de A. Tapaba el panel de B (y la de B se descartaba). Cada respuesta sólo se
     * enseña si es del toque que el panel sigue esperando.
     */
    @Test
    fun `r7 39 - la respuesta vieja de otra coach no ocupa el panel de la que sigue esperando`() = prueba {
        val deA = CompletableDeferred<Result<CoachClock>>()
        val deB = CompletableDeferred<Result<CoachClock>>()
        coEvery { api.coachClock(any(), any(), any()) } coAnswers { if (firstArg<String>() == "1111") deA.await() else deB.await() }
        arrancar()
        invocar(kiosk.onCoach)
        pin("1111")
        invocar(kiosk.onCoachRegister) // A
        kiosk.forgetRoster() // cambió la sucursal: la D3 vuelve a la bienvenida
        runCurrent()
        invocar(kiosk.onCoach)
        pin("2222")
        invocar(kiosk.onCoachRegister) // B

        deA.complete(Result.success(CoachClock(CoachResultado.CLOCKED_IN, "Ana", "2026-11-30T12:02:00.000Z", null)))
        runCurrent()
        assertTrue("la respuesta de A tapó el panel de B", coach().sending)

        deB.complete(Result.success(CoachClock(CoachResultado.CLOCKED_OUT, "Bea", "2026-11-30T12:02:00.000Z", null)))
        runCurrent()
        assertEquals(CoachAviso.Hecho(CoachResultado.CLOCKED_OUT, "Bea", "6:02 a. m."), coach().aviso)
    }

    /**
     * Founder (1-dic): el aviso de éxito del Coach («✅ Entrada registrada · …») trae «Listo», que regresa a la lista al
     * instante. No cancela nada pendiente: aquí, el código de una alumna que sigue en camino.
     */
    @Test
    fun `Listo del aviso de exito regresa a la lista al instante y no cancela lo pendiente`() = prueba {
        val ana = com.avoqado.pos.kiosk.domain.KioskPerson("r1", "Ana Ruiz", false)
        coEvery { api.roster() } returns Result.success(
            com.avoqado.pos.kiosk.data.KioskRosterDto("Yoga", "2026-11-30T19:00:00.000Z", "María", listOf(ana), "2026-11-30T19:20:00.000Z", 1_200_000, 0, 1, "c1"),
        )
        val codigo = CompletableDeferred<Result<KioskCheckInApi.CodeRequest>>()
        coEvery { api.requestCode("r1", any()) } coAnswers { codigo.await() }
        coEvery { api.coachClock(any(), any(), any()) } returns ok(CoachResultado.CLOCKED_IN)
        arrancar()
        kiosk.onCheckIn?.invoke(ana.copy(classSessionId = "c1"))
        runCurrent()

        invocar(kiosk.onCoach)
        pin("1234")
        invocar(kiosk.onCoachRegister)
        assertTrue(coach().aviso is CoachAviso.Hecho)
        invocar(kiosk.onCoachDone)

        assertTrue("Listo no regresó a la lista", kiosk.content.value is KioskContent.Roster)
        codigo.complete(Result.success(KioskCheckInApi.CodeRequest.Sent("34", null, true, false, 3, 2, 30_000, false)))
        runCurrent()
        val r = kiosk.content.value as KioskContent.Roster
        assertEquals("el código de la alumna se canceló", com.avoqado.pos.kiosk.domain.KioskCodePanel.Stage.Enter, r.panels.getValue("r1").stage)
        assertTrue(listOf(CoachResultado.CLOCKED_IN, CoachResultado.CLOCKED_OUT, CoachResultado.CLOCKED_OUT_FROM_BREAK).all {
            com.avoqado.pos.kiosk.domain.conListo(it)
        })
        assertFalse(com.avoqado.pos.kiosk.domain.conListo(CoachResultado.STALE_CLOSED))
    }

    /**
     * Founder (1-dic): «Comprar paquete» no enseñaba nada mientras cargaba y cada toque de más cancelaba y volvía a pedir (en la
     * demo, 9 pedidos en el mismo segundo). Al primer toque «Cargando paquetes…»; los demás no hacen nada.
     */
    @Test
    fun `cinco toques a Comprar paquete piden los paquetes una sola vez`() = prueba {
        val lista = CompletableDeferred<Result<List<KioskCheckInApi.Pack>>>()
        coEvery { api.packs() } coAnswers { lista.await() }
        arrancar()
        repeat(5) { invocar(kiosk.onSeePacks) }

        coVerify(exactly = 1) { api.packs() }
        assertEquals(true, (kiosk.content.value as KioskContent.Offer).loading)
        lista.complete(Result.success(listOf(KioskCheckInApi.Pack("p1", "Premium 20", 590_000, null, 120))))
        runCurrent()
        val oferta = kiosk.content.value as KioskContent.Offer
        assertFalse(oferta.loading)
        assertEquals(listOf("Premium 20"), oferta.packs.map { it.name })
    }

    @Test
    fun `el panel Coach no es del reloj, ni la compra confirmada`() {
        assertFalse(tickerOwnsScreen(KioskContent.Coach()))
        assertFalse(tickerOwnsScreen(KioskContent.Purchased(pack)))
        assertEquals(
            "✅ Salida registrada · terminó tu descanso · 6:02 a. m.",
            textoDelCoach(CoachAviso.Hecho(CoachResultado.CLOCKED_OUT_FROM_BREAK, "Ana", "6:02 a. m.")),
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

    private fun TestScope.pagar(purchase: KioskPurchase?, paquete: KioskPack = pack) {
        coEvery { api.packCheckout(any(), any(), any(), any(), any()) } returns Result.success(PackCheckout("https://pay/x", "cs_1", null))
        coEvery { api.packCheckoutStatus("cs_1") } returns Result.success(PackCheckoutStatus(PackStatus.PAID, purchase))
        kiosk.show(KioskContent.Identify(country = com.avoqado.pos.designsystem.components.Countries.pinned.first(), national = "5512345678", forPack = paquete))
        invocar(kiosk.onSearch)
    }

    @Test
    fun `PAID con purchase pinta Compra confirmada con folio, vigencia y Imprimir si hay integrada`() = prueba {
        arrancar()
        pagar(compra)

        val p = kiosk.content.value as KioskContent.Purchased
        assertEquals(compra.copy(phone = "+525512345678"), p.purchase)
        assertEquals("Vigencia: hasta el 30 de dic, 2026", p.vigencia)
        assertTrue(p.canPrint)
    }

    /** hz:79185340:D6: una compra sin estrenar (`expiresAt` null con días) nunca dice «Sin vencimiento», ni en pantalla ni en papel. */
    @Test
    fun `compra sin estrenar dice Empieza en tu primera clase en la pantalla y en el papel`() = prueba {
        var recibo: com.avoqado.pos.printing.data.ReciboDeCompraDelKiosco? = null
        coEvery { printer.printKioskPurchaseReceipt(any(), any()) } coAnswers { recibo = firstArg(); PrintOutcome.Printed(1) }
        arrancar()
        pagar(compra.copy(expiresAt = null, daysFromFirstClass = 30))

        val p = kiosk.content.value as KioskContent.Purchased
        assertEquals("Empieza en tu primera clase · 30 días", p.vigencia)
        invocar(kiosk.onPrintReceipt)
        assertEquals("Empieza en tu primera clase · 30 días", recibo!!.vigencia)
    }

    /** hz:05efe1a4:D3 */
    @Test
    fun `un paquete de citas dice Empieza en tu primera cita y cuenta creditos, en la pantalla y en el papel`() = prueba {
        var recibo: com.avoqado.pos.printing.data.ReciboDeCompraDelKiosco? = null
        coEvery { printer.printKioskPurchaseReceipt(any(), any()) } coAnswers { recibo = firstArg(); PrintOutcome.Printed(1) }
        arrancar()
        pagar(compra.copy(expiresAt = null, daysFromFirstClass = 30, totalClasses = 5, productTypes = listOf("APPOINTMENTS_SERVICE")))

        assertEquals("Empieza en tu primera cita · 30 días", (kiosk.content.value as KioskContent.Purchased).vigencia)
        invocar(kiosk.onPrintReceipt)
        assertEquals("Empieza en tu primera cita · 30 días", recibo!!.vigencia)
        assertEquals("5 créditos", recibo!!.renglones.last())
    }

    @Test
    fun `compra sin estrenar de 1 dia, ya estrenada o normal`() = prueba {
        arrancar()
        pagar(compra.copy(expiresAt = null, daysFromFirstClass = 1))
        assertEquals("Empieza en tu primera clase · 1 día", (kiosk.content.value as KioskContent.Purchased).vigencia)

        // Ya estrenada (con fecha): se pinta como siempre.
        invocar(kiosk.onRestart)
        pagar(compra.copy(daysFromFirstClass = 30))
        assertEquals("Vigencia: hasta el 30 de dic, 2026", (kiosk.content.value as KioskContent.Purchased).vigencia)

        // Normal sin fecha (ni días): lo de hoy.
        invocar(kiosk.onRestart)
        pagar(compra.copy(expiresAt = null, daysFromFirstClass = null))
        assertEquals("Sin vencimiento", (kiosk.content.value as KioskContent.Purchased).vigencia)
    }

    @Test
    fun `PAID sin purchase de un paquete que cuenta desde la primera clase lo dice igual`() = prueba {
        arrancar()
        pagar(null, KioskPack("p1", "Premium 20", 590_000, null, 30, startsOnFirstClass = true))

        assertEquals("30 días desde tu primera clase", (kiosk.content.value as KioskContent.Purchased).vigencia)
    }

    @Test
    fun `PAID sin purchase de un paquete de citas dice primera cita`() = prueba {
        arrancar()
        pagar(null, KioskPack("p1", "Faciales", 590_000, null, 30, startsOnFirstClass = true, productTypes = listOf("APPOINTMENTS_SERVICE")))

        assertEquals("30 días desde tu primera cita", (kiosk.content.value as KioskContent.Purchased).vigencia)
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
        assertEquals("No se pudo imprimir. Tu ticket está en tu celular", textoDeImpresion(p.printing!!))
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

    @Test
    fun `el recibo lleva el telefono TECLEADO con formato, no el que mande el servidor`() = prueba {
        var recibo: com.avoqado.pos.printing.data.ReciboDeCompraDelKiosco? = null
        coEvery { printer.printKioskPurchaseReceipt(any(), any()) } coAnswers { recibo = firstArg(); PrintOutcome.Printed(1) }
        arrancar()
        // Codex contacto r2 #3: aunque la respuesta trajera otro número (la ficha cambió con el QR abierto), sale el tecleado.
        pagar(compra.copy(phone = "+525599990000"))
        invocar(kiosk.onPrintReceipt)

        assertEquals("55 1234 5678", recibo!!.telefono)
    }
}
