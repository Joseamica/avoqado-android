package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.VENUE_ID
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.ComprobantesDeRetiroPorImprimir
import com.avoqado.pos.cashdrawer.data.EndOfDaySummary
import com.avoqado.pos.cashdrawer.data.LlegoDespues
import com.avoqado.pos.cashdrawer.data.LoQueLlegoDespues
import com.avoqado.pos.cashdrawer.data.MovimientoQueLlegoDespues
import com.avoqado.pos.cashdrawer.data.UnpaidAreaTicket
import com.avoqado.pos.cashdrawer.data.UnpaidAreaTickets
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.esperarSuTrabajo
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.PermissionOverrideRepository
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Imprimir el corte NO puede depender del servidor (hz:ddfcd1d0:D2).
 *
 * La sección «Vales sin cobrar» del papel sale de una consulta al «Cierre del día» del servidor, hecha al imprimir. Con el
 * WiFi bien y el servidor colgado, esa consulta tardaba lo que tarda en rendirse el cliente HTTP (30 s para conectar y 30 s
 * para leer): el cajero tocaba «Imprimir corte» y no salía papel. La consulta es opcional: tiene un tope corto y, vencido, el
 * corte sale sin la sección.
 *
 * El ViewModel es el de verdad; el repositorio y la impresora son falsos. El tope se mide con el reloj de la prueba (no se
 * espera de verdad) y, aparte, con una consulta que BLOQUEA su hilo y con el repositorio de verdad sobre un servidor que no
 * contesta (ahí se comprueba que la llamada HTTP se cancela).
 *
 * También vive aquí lo que encontró la auditoría: el papel de una sucursal nunca lleva vales de otra, cuándo ni se pregunta
 * (sólo el corte de otro día: lo que el aparato recuerde de los ajustes de vales NO cuenta) y que un toque es un papel.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CorteNoEsperaALosValesTest {

    private val despachador = UnconfinedTestDispatcher()

    @get:Rule val main = MainDispatcherRule(despachador)

    // MARK: - Andamio

    private val ahora = System.currentTimeMillis()

    private val hoy = EndOfDaySummary(
        from = java.time.Instant.ofEpochMilli(ahora - 3_600_000).toString(),
        to = java.time.Instant.ofEpochMilli(ahora + 3_600_000).toString(),
        unpaidAreaTickets = UnpaidAreaTickets(
            count = 1,
            totalCents = 18_550,
            tickets = listOf(UnpaidAreaTicket("9100000017", "Cremería", 18_550, java.time.Instant.ofEpochMilli(ahora).toString(), "Rosa Pérez", "PC Cremería", "ISSUED")),
        ),
    )

    private val cerrada = CashDrawerSessionEntity(
        id = "s1",
        venueId = VENUE_ID,
        deviceName = "Caja 1",
        openedByStaffId = "st1",
        openedByName = "Ana Ruiz",
        openedAt = ahora - 1_800_000,
        startingAmountCents = 50_000,
        closedAt = ahora,
        actualAmountCents = 50_000,
    )

    private var hayRed = true
    private val red = mockk<ConnectivityMonitor>(relaxed = true).also {
        every { it.isConnected } answers { MutableStateFlow(hayRed) }
        every { it.isServerReachable } answers { MutableStateFlow(hayRed) }
    }

    private val papeles: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var impresora: SavedPrinter? = SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
    private val printer = mockk<PrinterService>(relaxed = true).also {
        every { it.getDefaultPrinter(PrinterRole.RECEIPT) } answers { impresora }
        coEvery { it.sendPrintData(any(), any()) } coAnswers { papeles += String(firstArg<ByteArray>(), Charsets.ISO_8859_1) }
    }

    private val repo = mockk<CashDrawerRepository>(relaxed = true).also { every { it.venueName } returns "Un negocio" }

    /** La sucursal en la que está el usuario AHORA; una prueba la cambia a media espera. */
    private var sucursalActiva: String? = VENUE_ID
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } answers { sucursalActiva } }

    private val roles = mockk<RoleManager>(relaxed = true).also { every { it.hasVenuePermission(any(), any()) } returns true }

    private val pantallas = mutableListOf<CashDrawerViewModel>()
    private val aparte = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After fun fin() {
        pantallas.forEach { it.esperarSuTrabajo() }
        aparte.cancel()
    }

    private fun vm() = CashDrawerViewModel(
        repo, printer, roles, mockk<TpvSettingsRepository>(relaxed = true), red, mockk<PermissionOverrideRepository>(),
        mockk<ComprobantesDeRetiroPorImprimir>(relaxed = true).also { coEvery { it.pendientes(any()) } returns emptyList() }, storage,
    ).also { pantallas += it }

    private fun imprimir(vm: CashDrawerViewModel, caja: CashDrawerSessionEntity = cerrada) {
        every { repo.corte(caja.id) } returns flowOf(
            CashDrawerRepository.CorteDeLaCaja(caja, emptyList(), CashDrawerRepository.EstadoDelCorte(false, CorteTicketBuilder.SIN_CONTEO, null)),
        )
        vm.printCorte(caja.id, tenders = emptyList(), venueName = "Un negocio")
    }

    /** Deja correr el reloj de la prueba [ms] milisegundos (nadie espera de verdad). */
    private fun pasan(ms: Long) {
        despachador.scheduler.advanceTimeBy(ms)
        despachador.scheduler.runCurrent()
    }

    // MARK: - «Ver más» de «Llegó después»

    private val bloque = LoQueLlegoDespues(listOf(MovimientoQueLlegoDespues("PAY_OUT", -5_000, ahora)), "c1", -13_000, 13_000)

    @Test
    fun `Ver mas se apaga mientras carga y un segundo toque no pide otra pagina`() {
        val contesta = CompletableDeferred<LoQueLlegoDespues?>()
        coEvery { repo.paginaDeLlegoDespues("s1", "c1") } coAnswers { contesta.await() }
        val vm = vm()

        vm.verMasLlegoDespues("s1", bloque)
        assertTrue(vm.cargandoLlegoDespues.value)
        vm.verMasLlegoDespues("s1", bloque)
        contesta.complete(null)

        assertFalse(vm.cargandoLlegoDespues.value)
        coVerify(exactly = 1) { repo.paginaDeLlegoDespues("s1", "c1") }
    }

    // Codex v12 clientes r4 B1: dos páginas con otra diferencia (conteo corregido entre lecturas): la pantalla pega sus renglones y
    // conserva el total y la diferencia del bloque guardado; avanza su cursor en memoria.
    @Test
    fun `Ver mas pega las paginas en memoria y conserva la diferencia del bloque guardado`() {
        coEvery { repo.paginaDeLlegoDespues("s1", "c1") } returns
            LoQueLlegoDespues(listOf(MovimientoQueLlegoDespues("PAY_OUT", -8_000, ahora)), "c2", -21_000, 99_900)
        coEvery { repo.paginaDeLlegoDespues("s1", "c2") } returns
            LoQueLlegoDespues(listOf(MovimientoQueLlegoDespues("PAY_IN", 1_000, ahora)), null, -20_000, 77_700)
        val vm = vm()

        vm.verMasLlegoDespues("s1", bloque)
        vm.verMasLlegoDespues("s1", bloque)
        val enPantalla = LlegoDespues.enPantalla(bloque, vm.masLlegoDespues.value, "s1")

        assertEquals(listOf(-5_000, -8_000, 1_000), enPantalla.movimientos.map { it.montoCents })
        assertNull(enPantalla.siguiente)
        assertEquals(-13_000, enPantalla.totalCents)
        assertEquals(13_000, enPantalla.diferenciaCents)
    }

    // Codex v12 clientes r4 B2: con el corte cerrado abierto, volver la red corre UNA vez la sincronización del historial (la misma
    // de «Historial»); abrirlo ya con red no pide nada de más.
    @Test
    fun `volver la red con un corte cerrado abierto sincroniza el historial una vez`() {
        val vm = vm()
        clearMocks(repo, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)

        vm.redDelCorteCambio("s1", enLinea = true, cerrada = true)
        coVerify(exactly = 0) { repo.syncFromApi() }
        vm.redDelCorteCambio("s1", enLinea = false, cerrada = true)
        vm.redDelCorteCambio("s1", enLinea = true, cerrada = true)
        vm.redDelCorteCambio("s1", enLinea = true, cerrada = true)

        coVerify(exactly = 1) { repo.syncFromApi() }
    }

    // MARK: - El servidor contesta

    @Test
    fun `P1 con el servidor contestando el corte sale con la seccion de vales, sin esperar el tope`() {
        coEvery { repo.getEndOfDayDe(VENUE_ID) } returns hoy
        val vm = vm()

        imprimir(vm)

        assertEquals("salió un papel sin que pasara el tiempo", 1, papeles.size)
        assertTrue(papeles[0].contains("VALES SIN COBRAR ("))
        assertTrue(papeles[0].contains("9100000017"))
        assertEquals(CashDrawerViewModel.PrintCorteResult.Success(wasPartial = false), vm.printCorteResult.value)
    }

    // MARK: - El servidor no contesta

    @Test
    fun `P1 con el servidor colgado el corte sale al vencer el tope, completo y sin la seccion de vales`() {
        val nuncaContesta = CompletableDeferred<EndOfDaySummary?>()
        coEvery { repo.getEndOfDayDe(VENUE_ID) } coAnswers { nuncaContesta.await() }
        val vm = vm()

        imprimir(vm)
        assertTrue("mientras se pregunta por los vales todavía no hay papel", papeles.isEmpty())
        assertTrue(vm.isPrintingCorte.value)

        // El número va ESCRITO (no la constante): si alguien sube el tope a 5 s, esta prueba se pone roja.
        pasan(2_999)
        assertTrue("un milisegundo antes de los 3 s se sigue esperando", papeles.isEmpty())

        pasan(1)
        assertEquals("a los 3 s el corte sale", 1, papeles.size)
        assertTrue("el corte va completo", papeles[0].contains("CORTE DE CAJA") && papeles[0].contains("Conteo real"))
        assertFalse("sin la sección: no se consultó, no se afirma nada", papeles[0].contains("VALES SIN COBRAR"))
        assertEquals(CashDrawerViewModel.PrintCorteResult.Success(wasPartial = false), vm.printCorteResult.value)
        assertFalse(vm.isPrintingCorte.value)
    }

    @Test
    fun `P1 el tope es de 3 segundos exactos, no el del cliente HTTP`() {
        assertEquals("el cajero no espera el papel más de 3 s por una consulta opcional", 3_000L, TOPE_VALES_DEL_CORTE_MS)
    }

    @Test
    fun `una respuesta que llega despues del tope ya no cambia nada ni imprime otro papel`() {
        val tarde = CompletableDeferred<EndOfDaySummary?>()
        coEvery { repo.getEndOfDayDe(VENUE_ID) } coAnswers { tarde.await() }
        val vm = vm()

        imprimir(vm)
        pasan(3_000)
        tarde.complete(hoy)
        pasan(60_000)

        assertEquals(1, papeles.size)
        assertFalse(papeles[0].contains("VALES SIN COBRAR"))
    }

    @Test
    fun `si la consulta truena el corte sale igual, sin la seccion`() {
        coEvery { repo.getEndOfDayDe(VENUE_ID) } throws IOException("se cayó la conexión")
        val vm = vm()

        imprimir(vm)

        assertEquals(1, papeles.size)
        assertFalse(papeles[0].contains("VALES SIN COBRAR"))
    }

    @Test
    fun `sin red ni se pregunta, el corte sale al instante`() {
        hayRed = false
        val vm = vm()

        imprimir(vm)

        assertEquals(1, papeles.size)
        assertFalse(papeles[0].contains("VALES SIN COBRAR"))
        coVerify(exactly = 0) { repo.getEndOfDayDe(any()) }
    }

    // MARK: - La consulta que BLOQUEA su hilo (como la llamada HTTP de verdad)

    /**
     * La llamada real es un `execute()` bloqueante dentro de `withContext(Dispatchers.IO)`: cancelarla no la suelta, y quien la
     * espera DENTRO de un `withTimeout` se queda hasta que el hilo termina. Por eso la consulta corre aparte y sólo se espera
     * su resultado. Aquí el reloj es el de verdad: la consulta duerme 3 s y el tope es de 150 ms.
     */
    @Test
    fun `P1 una consulta que bloquea su hilo tampoco frena a quien imprime`() = runBlocking {
        val empezo = System.nanoTime()

        val vales = valesSinCobrarDelCorte(
            alcance = aparte, enLinea = true, cierreMillis = ahora, sucursalDelCorte = VENUE_ID, sucursalActiva = { VENUE_ID }, topeMs = 150,
        ) {
            withContext(Dispatchers.IO) {
                Thread.sleep(3_000)
                hoy
            }
        }

        val tardoMs = (System.nanoTime() - empezo) / 1_000_000
        assertNull("vencido el tope no hay vales que imprimir", vales)
        assertTrue("regresó en $tardoMs ms: no esperó los 3 s de la consulta", tardoMs < 1_000)
    }

    @Test
    fun `la consulta que contesta a tiempo entrega los vales de hoy con su dia`() = runBlocking {
        val delDia = valesSinCobrarDelCorte(
            alcance = aparte, enLinea = true, cierreMillis = ahora, sucursalDelCorte = VENUE_ID, sucursalActiva = { VENUE_ID }, topeMs = 5_000,
        ) { hoy }
        assertNotNull(delDia)
        assertEquals(hoy.from, delDia!!.desde)
        assertEquals(hoy.unpaidAreaTickets, delDia.vales)
    }

    // MARK: - El papel de una sucursal nunca lleva vales de otra

    @Test
    fun `P1 se pregunta por la sucursal de la caja del corte, no por la que este activa en el repositorio`() {
        coEvery { repo.getEndOfDayDe(VENUE_ID) } returns hoy
        val vm = vm()

        imprimir(vm)

        coVerify(exactly = 1) { repo.getEndOfDayDe(VENUE_ID) }
        coVerify(exactly = 0) { repo.getEndOfDay() }
    }

    @Test
    fun `P1 si el usuario cambia de sucursal mientras se espera, la respuesta se tira y el corte sale sin vales`() {
        val respuesta = CompletableDeferred<EndOfDaySummary?>()
        coEvery { repo.getEndOfDayDe(any()) } coAnswers { respuesta.await() }
        val vm = vm()

        imprimir(vm)
        assertTrue(papeles.isEmpty())
        sucursalActiva = "venue-B"
        // Llega una respuesta con vales (de quien sea): ya no es de la sucursal que está en pantalla.
        respuesta.complete(hoy)
        despachador.scheduler.runCurrent()

        assertEquals(1, papeles.size)
        assertTrue(papeles[0].contains("CORTE DE CAJA"))
        assertFalse("el papel de una sucursal nunca lleva vales de otra", papeles[0].contains("VALES SIN COBRAR"))
        coVerify(exactly = 0) { repo.getEndOfDayDe("venue-B") }
    }

    @Test
    fun `P1 el corte de una caja de otra sucursal que la activa ni pregunta`() {
        val vm = vm()

        imprimir(vm, cerrada.copy(venueId = "venue-B"))

        assertEquals(1, papeles.size)
        assertFalse(papeles[0].contains("VALES SIN COBRAR"))
        coVerify(exactly = 0) { repo.getEndOfDayDe(any()) }
    }

    // MARK: - Cuándo ni se pregunta (el corte sale al instante aunque el servidor esté colgado)

    @Test
    fun `P1 reimprimir el corte de otro dia no pregunta por los vales`() {
        val nuncaContesta = CompletableDeferred<EndOfDaySummary?>()
        coEvery { repo.getEndOfDayDe(any()) } coAnswers { nuncaContesta.await() }
        val vm = vm()

        imprimir(vm, cerrada.copy(openedAt = ahora - 3 * 86_400_000L - 1_800_000, closedAt = ahora - 3 * 86_400_000L))

        assertEquals("salió sin esperar ni un milisegundo", 1, papeles.size)
        assertFalse(papeles[0].contains("VALES SIN COBRAR"))
        coVerify(exactly = 0) { repo.getEndOfDayDe(any()) }
    }

    /**
     * El aparato puede recordar un «apagado» de los vales que ya no es cierto (el dueño los prendió a medio turno) o que sólo
     * habla del plan (venció con vales pendientes, que el servidor sigue reportando a propósito). Saltarse la consulta con ese
     * dato escondía vales: se prefiere esperar hasta 3 s en un caso raro. Decide siempre el servidor.
     */
    @Test
    fun `P1 el corte no decide con lo que el aparato recuerde de los vales, siempre le pregunta al servidor`() {
        coEvery { repo.getEndOfDayDe(VENUE_ID) } returns hoy

        imprimir(vm())

        assertEquals(1, papeles.size)
        assertTrue(papeles[0].contains("VALES SIN COBRAR ("))
        coVerify(exactly = 1) { repo.getEndOfDayDe(VENUE_ID) }
        // Y no tiene de dónde sacar ese recuerdo: la pantalla de Caja ya no recibe los ajustes de vales del aparato.
        assertTrue(
            "CashDrawerViewModel volvió a depender de los ajustes locales de vales",
            CashDrawerViewModel::class.java.declaredFields.none { it.type == AreaTicketRepository::class.java },
        )
    }

    // MARK: - Un toque, un papel

    private val abierta get() = cerrada.copy(closedAt = null, actualAmountCents = null)

    /**
     * El corte parcial pregunta al servidor antes de imprimir, y «Imprimiendo…» se marcaba después: dos toques seguidos
     * imprimían dos papeles, y el primero que terminaba volvía a habilitar el botón. La guarda se toma al ENTRAR.
     */
    @Test
    fun `P1 dos toques seguidos al corte parcial imprimen un solo papel`() {
        coEvery { repo.getEndOfDayDe(VENUE_ID) } returns hoy
        val vm = vm()
        val sincronizando = CompletableDeferred<Boolean>()
        coEvery { repo.syncFromApi() } coAnswers { sincronizando.await() }

        vm.printPartialCorte(abierta, emptyList())
        assertTrue("dice «Imprimiendo…» desde el primer toque", vm.isPrintingCorte.value)
        vm.printPartialCorte(abierta, emptyList())
        sincronizando.complete(true)
        despachador.scheduler.runCurrent()

        assertEquals("un toque, un papel", 1, papeles.size)
        assertTrue(papeles[0].contains("CORTE PARCIAL"))
        assertFalse(vm.isPrintingCorte.value)

        // Terminado el primero, otro toque sí imprime: la guarda se soltó.
        coEvery { repo.syncFromApi() } returns true
        vm.printPartialCorte(abierta, emptyList())
        assertEquals(2, papeles.size)
    }

    @Test
    fun `P1 dos toques seguidos al corte de caja imprimen un solo papel`() {
        val respuesta = CompletableDeferred<EndOfDaySummary?>()
        coEvery { repo.getEndOfDayDe(VENUE_ID) } coAnswers { respuesta.await() }
        val vm = vm()

        imprimir(vm)
        imprimir(vm)
        respuesta.complete(hoy)
        despachador.scheduler.runCurrent()

        assertEquals("un toque, un papel", 1, papeles.size)
        assertFalse(vm.isPrintingCorte.value)

        imprimir(vm)
        assertEquals("terminado el primero, otro toque sí imprime", 2, papeles.size)
    }

    @Test
    fun `un toque con el parcial en curso tampoco imprime el corte de caja`() {
        coEvery { repo.getEndOfDayDe(VENUE_ID) } returns hoy
        val vm = vm()
        val sincronizando = CompletableDeferred<Boolean>()
        coEvery { repo.syncFromApi() } coAnswers { sincronizando.await() }

        vm.printPartialCorte(abierta, emptyList())
        imprimir(vm)
        sincronizando.complete(true)
        despachador.scheduler.runCurrent()

        assertEquals(1, papeles.size)
        assertTrue(papeles[0].contains("CORTE PARCIAL"))
    }

    /** La otra dirección (Codex r3): el corte de caja en curso —esperando los vales— y un toque al parcial. */
    @Test
    fun `un toque al parcial con el corte de caja en curso tampoco imprime otro papel`() {
        val respuesta = CompletableDeferred<EndOfDaySummary?>()
        coEvery { repo.getEndOfDayDe(VENUE_ID) } coAnswers { respuesta.await() }
        coEvery { repo.syncFromApi() } returns true
        val vm = vm()

        imprimir(vm)
        vm.printPartialCorte(abierta, emptyList())
        respuesta.complete(hoy)
        despachador.scheduler.runCurrent()

        assertEquals("un solo papel, el del corte de caja", 1, papeles.size)
        assertFalse(papeles[0].contains("CORTE PARCIAL"))
        assertFalse(vm.isPrintingCorte.value)

        // Terminado el corte de caja, el parcial sí imprime.
        vm.printPartialCorte(abierta, emptyList())
        despachador.scheduler.runCurrent()
        assertEquals(2, papeles.size)
        assertTrue(papeles[1].contains("CORTE PARCIAL"))
    }

    @Test
    fun `sin impresora el toque avisa y no deja la guarda tomada`() {
        coEvery { repo.getEndOfDayDe(VENUE_ID) } returns hoy
        val vm = vm()
        impresora = null

        imprimir(vm)

        assertTrue(papeles.isEmpty())
        assertTrue(vm.printCorteResult.value is CashDrawerViewModel.PrintCorteResult.Failure)
        assertFalse(vm.isPrintingCorte.value)

        impresora = SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
        imprimir(vm)
        assertEquals(1, papeles.size)
    }

    /** hz:f6af617a:D1: un rollo de 58 mm en una impresora de 80; sin su margen el corte sale mocho de la izquierda. */
    @Test
    fun `el corte sale con el margen que el negocio le puso a su impresora`() {
        coEvery { repo.getEndOfDayDe(VENUE_ID) } returns hoy
        val vm = vm()
        impresora = impresora!!.copy(paperWidthMm = 58, leftMarginChars = 5)
        imprimir(vm)
        assertTrue(papeles.single().contains("\u001DL\u003C\u0000")) // GS L, 5 columnas de 12 puntos
    }

    @Test
    fun `el dia de hoy es el dia de negocio, de 4 00 a 4 00 en la hora del negocio`() {
        // Zona por defecto de las pruebas: America/Mexico_City (UTC-6). Las 4:00 de allá son las 10:00 UTC.
        val cuatro = java.time.Instant.parse("2026-12-02T10:00:00.000Z").toEpochMilli()
        val hora = 3_600_000L
        assertTrue(corteDeHoy(cierreMillis = cuatro, ahoraMillis = cuatro + hora))
        assertFalse(corteDeHoy(cierreMillis = cuatro - 60_000, ahoraMillis = cuatro + 60_000))
        assertTrue(corteDeHoy(cierreMillis = cuatro - hora, ahoraMillis = cuatro - 60_000))
    }

    @Test
    fun `P1 hz D12 la caja cerrada a las 23 50 y reimpresa a la 1 30 es del mismo dia y lleva los vales de su noche`() {
        val cierre = java.time.Instant.parse("2026-12-05T05:50:00.000Z").toEpochMilli() // 4-dic 23:50
        val reimpresion = java.time.Instant.parse("2026-12-05T07:30:00.000Z").toEpochMilli() // 5-dic 1:30
        assertTrue(corteDeHoy(cierreMillis = cierre, ahoraMillis = reimpresion))
    }

    // MARK: - Al vencer el tope, la llamada HTTP se cancela de verdad

    /**
     * El repositorio de verdad sobre un servidor que acepta la petición y no contesta. Antes, vencido el tope el papel salía
     * pero la llamada seguía viva hasta que se rendía el cliente HTTP (30 s); ahora se cancela en ese momento.
     */
    @Test
    fun `P1 al vencer el tope la llamada al servidor se cancela, no se queda colgada`() = runBlocking {
        val enVuelo = CompletableFuture<okhttp3.Call>()
        val suelta = CountDownLatch(1)
        val servidorQueNoContesta = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                enVuelo.complete(chain.call())
                suelta.await(10, TimeUnit.SECONDS)
                throw IOException("nadie contestó")
            }
            .build()
        val repositorio = cashDrawerRepo(dao = mockk(relaxed = true), client = servidorQueNoContesta)
        try {
            val empezo = System.nanoTime()

            val vales = valesSinCobrarDelCorte(
                alcance = aparte, enLinea = true, cierreMillis = ahora, sucursalDelCorte = VENUE_ID, sucursalActiva = { VENUE_ID }, topeMs = 200,
            ) { repositorio.getEndOfDayDe(it) }

            val tardoMs = (System.nanoTime() - empezo) / 1_000_000
            assertNull(vales)
            assertTrue("regresó en $tardoMs ms", tardoMs < 1_000)
            val llamada = enVuelo.get(2, TimeUnit.SECONDS)
            assertTrue("la petición era a la sucursal de la caja", llamada.request().url.encodedPath.endsWith("/mobile/venues/$VENUE_ID/end-of-day"))
            assertEquals("pide el día de negocio (hz:117e7d39:D12)", "diaDeNegocio=1", llamada.request().url.query)
            val limite = System.currentTimeMillis() + 2_000
            while (!llamada.isCanceled() && System.currentTimeMillis() < limite) Thread.sleep(10)
            assertTrue("la llamada HTTP quedó cancelada al vencer el tope", llamada.isCanceled())
        } finally {
            suelta.countDown()
        }
    }
}
