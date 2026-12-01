package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.VENUE_ID
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.ComprobantesDeRetiroPorImprimir
import com.avoqado.pos.cashdrawer.data.EndOfDaySummary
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

/**
 * Imprimir el corte NO puede depender del servidor (hz:ddfcd1d0:D2).
 *
 * La sección «Vales sin cobrar» del papel sale de una consulta al «Cierre del día» del servidor, hecha al imprimir. Con el
 * WiFi bien y el servidor colgado, esa consulta tardaba lo que tarda en rendirse el cliente HTTP (30 s para conectar y 30 s
 * para leer): el cajero tocaba «Imprimir corte» y no salía papel. La consulta es opcional: tiene un tope corto y, vencido, el
 * corte sale sin la sección.
 *
 * El ViewModel es el de verdad; el repositorio y la impresora son falsos. El tope se mide con el reloj de la prueba (no se
 * espera de verdad) y, aparte, con una consulta que BLOQUEA su hilo como lo hace la llamada HTTP real.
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
    private val printer = mockk<PrinterService>(relaxed = true).also {
        every { it.getDefaultPrinter(PrinterRole.RECEIPT) } returns
            SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
        coEvery { it.sendPrintData(any(), any()) } coAnswers { papeles += String(firstArg<ByteArray>(), Charsets.ISO_8859_1) }
    }

    private val repo = mockk<CashDrawerRepository>(relaxed = true).also { every { it.venueName } returns "Un negocio" }
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns VENUE_ID }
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

    private fun imprimir(vm: CashDrawerViewModel) =
        vm.printCorte(session = cerrada, events = emptyList(), tenders = emptyList(), venueName = "Un negocio")

    /** Deja correr el reloj de la prueba [ms] milisegundos (nadie espera de verdad). */
    private fun pasan(ms: Long) {
        despachador.scheduler.advanceTimeBy(ms)
        despachador.scheduler.runCurrent()
    }

    // MARK: - El servidor contesta

    @Test
    fun `P1 con el servidor contestando el corte sale con la seccion de vales, sin esperar el tope`() {
        coEvery { repo.getEndOfDay() } returns hoy
        val vm = vm()

        imprimir(vm)

        assertEquals("salió un papel sin que pasara el tiempo", 1, papeles.size)
        assertTrue(papeles[0].contains("VALES SIN COBRAR (HOY)"))
        assertTrue(papeles[0].contains("9100000017"))
        assertEquals(CashDrawerViewModel.PrintCorteResult.Success(wasPartial = false), vm.printCorteResult.value)
    }

    // MARK: - El servidor no contesta

    @Test
    fun `P1 con el servidor colgado el corte sale al vencer el tope, completo y sin la seccion de vales`() {
        val nuncaContesta = CompletableDeferred<EndOfDaySummary?>()
        coEvery { repo.getEndOfDay() } coAnswers { nuncaContesta.await() }
        val vm = vm()

        imprimir(vm)
        assertTrue("mientras se pregunta por los vales todavía no hay papel", papeles.isEmpty())
        assertTrue(vm.isPrintingCorte.value)

        pasan(TOPE_VALES_DEL_CORTE_MS - 1)
        assertTrue("un milisegundo antes del tope se sigue esperando", papeles.isEmpty())

        pasan(1)
        assertEquals("al vencer el tope el corte sale", 1, papeles.size)
        assertTrue("el corte va completo", papeles[0].contains("CORTE DE CAJA") && papeles[0].contains("Conteo real"))
        assertFalse("sin la sección: no se consultó, no se afirma nada", papeles[0].contains("VALES SIN COBRAR"))
        assertEquals(CashDrawerViewModel.PrintCorteResult.Success(wasPartial = false), vm.printCorteResult.value)
        assertFalse(vm.isPrintingCorte.value)
    }

    @Test
    fun `el tope es corto, de unos segundos, y no el del cliente HTTP`() {
        assertTrue("el cajero no espera el papel más de 5 s por una consulta opcional", TOPE_VALES_DEL_CORTE_MS in 1_000L..5_000L)
    }

    @Test
    fun `una respuesta que llega despues del tope ya no cambia nada ni imprime otro papel`() {
        val tarde = CompletableDeferred<EndOfDaySummary?>()
        coEvery { repo.getEndOfDay() } coAnswers { tarde.await() }
        val vm = vm()

        imprimir(vm)
        pasan(TOPE_VALES_DEL_CORTE_MS)
        tarde.complete(hoy)
        pasan(60_000)

        assertEquals(1, papeles.size)
        assertFalse(papeles[0].contains("VALES SIN COBRAR"))
    }

    @Test
    fun `si la consulta truena el corte sale igual, sin la seccion`() {
        coEvery { repo.getEndOfDay() } throws IOException("se cayó la conexión")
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
        coVerify(exactly = 0) { repo.getEndOfDay() }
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

        val vales = valesSinCobrarDelCorte(alcance = aparte, enLinea = true, cierreMillis = ahora, topeMs = 150) {
            withContext(Dispatchers.IO) {
                Thread.sleep(3_000)
                hoy
            }
        }

        val tardoMs = (System.nanoTime() - empezo) / 1_000_000
        assertNull("vencido el tope no hay vales que imprimir", vales)
        assertTrue("regresó en $tardoMs ms: no esperó los 3 s de la consulta", tardoMs < 1_500)
    }

    @Test
    fun `la consulta que contesta a tiempo entrega los vales de hoy, y los de otro dia no van`() = runBlocking {
        assertNotNull(valesSinCobrarDelCorte(alcance = aparte, enLinea = true, cierreMillis = ahora, topeMs = 5_000) { hoy })
        assertNull(valesSinCobrarDelCorte(alcance = aparte, enLinea = true, cierreMillis = ahora - 86_400_000, topeMs = 5_000) { hoy })
        assertNull(valesSinCobrarDelCorte(alcance = aparte, enLinea = false, cierreMillis = ahora, topeMs = 5_000) { hoy })
    }
}
