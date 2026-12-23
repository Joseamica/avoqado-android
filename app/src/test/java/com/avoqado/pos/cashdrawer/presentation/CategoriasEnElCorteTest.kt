package com.avoqado.pos.cashdrawer.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.VENUE_ID
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CategoriasDelCorte
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.EndOfDaySummary
import com.avoqado.pos.cashdrawer.data.VentasPorCategoria
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.esperarSuTrabajo
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * hz:310453f8:D3 · «Ventas por categoría» en el corte: cada lectura es de SU corte, y ni cerrar ni imprimir dependen de ella. El
 * ViewModel es el de verdad; el repositorio y la impresora son falsos y el tope se mide con el reloj de la prueba.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CategoriasEnElCorteTest {

    private val despachador = UnconfinedTestDispatcher()

    @get:Rule val main = MainDispatcherRule(despachador)

    private val ahora = System.currentTimeMillis()
    private val abierta = CashDrawerSessionEntity(
        id = "s1", venueId = VENUE_ID, deviceName = "Caja 1", openedByStaffId = "st1", openedByName = "Ana Ruiz",
        openedAt = ahora - 1_800_000, startingAmountCents = 50_000,
    )
    private val cerrada = abierta.copy(status = "CLOSED", closedAt = ahora, actualAmountCents = 50_000)
    private val otra = cerrada.copy(id = "s2", openedAt = ahora - 9_000_000, closedAt = ahora - 8_000_000)

    private fun lista(nombre: String, cents: Int) =
        VentasPorCategoria.Lista(listOf(VentasPorCategoria.Renglon(nombre, 1, cents)), cents)

    private var hayRed = true
    private val red = mockk<ConnectivityMonitor>(relaxed = true).also {
        every { it.isConnected } answers { MutableStateFlow(hayRed) }
        every { it.isServerReachable } answers { MutableStateFlow(hayRed) }
    }
    private val papeles = mutableListOf<String>()
    private val printer = mockk<PrinterService>(relaxed = true).also {
        every { it.getDefaultPrinter(PrinterRole.RECEIPT) } returns
            SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
        coEvery { it.sendPrintData(any(), any()) } coAnswers { papeles += String(firstArg<ByteArray>(), Charsets.ISO_8859_1) }
    }
    private val repo = mockk<CashDrawerRepository>(relaxed = true).also {
        coEvery { it.getEndOfDayDe(any()) } returns null
        coEvery { it.getCategoriasDelCorte(any(), any()) } returns VentasPorCategoria.NoDisponible
        coEvery { it.getSession("s1") } returns abierta
    }
    private var sucursalActiva = VENUE_ID
    private var puedeVerEsperado = true
    // `lazy`: el ViewModel nace ya con el reloj de la prueba puesto (la regla corre después de crear la clase).
    private val vm by lazy { CashDrawerViewModel(
        repo, printer, mockk<RoleManager>(relaxed = true).also { every { it.hasVenuePermission(any(), any()) } answers { puedeVerEsperado } },
        mockk(relaxed = true), red, mockk(), mockk(relaxed = true),
        mockk<SecureStorage>(relaxed = true).also { every { it.venueId } answers { sucursalActiva } },
    ) }
    private val llave = llaveDelCorte(cerrada)

    @After fun fin() {
        vm.viewModelScope.coroutineContext.cancelChildren()   // las consultas que una prueba dejó colgadas a propósito
        vm.esperarSuTrabajo()
    }

    private fun imprimir(
        caja: CashDrawerSessionEntity = cerrada,
        tenders: List<CashDrawerRepository.TenderRow>? = listOf(CashDrawerRepository.TenderRow("CASH", 5_000)),
    ) {
        every { repo.corte(caja.id) } returns flowOf(
            CashDrawerRepository.CorteDeLaCaja(caja, emptyList(), CashDrawerRepository.EstadoDelCorte(false, CorteTicketBuilder.SIN_CONTEO, null)),
        )
        vm.printCorte(caja.id, tenders = tenders, venueName = "Un negocio")
    }

    private fun pasan(ms: Long) = despachador.scheduler.run { advanceTimeBy(ms); runCurrent() }

    private fun plano(papel: String) = papel.replace(Regex("""\s+"""), " ")

    // MARK: - Cada lectura es de su corte

    @Test fun `P1 una lectura lenta de un corte no se ve en otro, y sólo publica la ultima`() {
        val lentaDeA = CompletableDeferred<VentasPorCategoria>()
        coEvery { repo.getCategoriasDelCorte("s1", any()) } coAnswers { lentaDeA.await() } andThen lista("Tacos", 200)
        coEvery { repo.getCategoriasDelCorte("s2", any()) } returns lista("Bebidas", 100)

        vm.loadCategorias(llave, "s1")
        vm.loadCategorias(llaveDelCorte(otra), "s2")
        assertEquals(VentasPorCategoria.Consultando, vm.categorias.value[llave])
        vm.loadCategorias(llave, "s1")
        lentaDeA.complete(lista("vieja", 1))

        assertEquals(lista("Tacos", 200), vm.categorias.value[llave])
        assertEquals(lista("Bebidas", 100), vm.categorias.value[llaveDelCorte(otra)])
    }

    @Test fun `al volver la red se piden si faltan, y si ya estan no`() {
        vm.loadCategorias(llave, "s1")
        assertEquals(VentasPorCategoria.NoDisponible, vm.categorias.value[llave])
        coEvery { repo.getCategoriasDelCorte("s1", any()) } returns lista("Tacos", 200)

        vm.recargarCategoriasSiFaltan(llave, "s1")
        vm.recargarCategoriasSiFaltan(llave, "s1")

        assertEquals(lista("Tacos", 200), vm.categorias.value[llave])
        coVerify(exactly = 2) { repo.getCategoriasDelCorte("s1", any()) }
    }

    @Test fun `si la red vuelve con la lectura en vuelo y esa falla, se piden otra vez una sola`() {
        val enVuelo = CompletableDeferred<VentasPorCategoria>()
        coEvery { repo.getCategoriasDelCorte("s1", any()) } coAnswers { enVuelo.await() } andThen VentasPorCategoria.NoDisponible

        vm.loadCategorias(llave, "s1")
        vm.recargarCategoriasSiFaltan(llave, "s1")
        enVuelo.complete(VentasPorCategoria.NoDisponible)

        assertEquals(VentasPorCategoria.NoDisponible, vm.categorias.value[llave])
        coVerify(exactly = 2) { repo.getCategoriasDelCorte("s1", any()) }
    }

    @Test fun `en el parcial, reintentar y volver la red piden las dos partes, para que no digan horas distintas`() {
        val parcial = llaveDelCorte(abierta)
        val filas = listOf(CashDrawerRepository.TenderRow("CASH", 200))
        coEvery { repo.getTenderBreakdown(any(), any(), any()) } returns filas
        vm.cargarParcial(abierta)
        assertEquals(VentasPorCategoria.NoDisponible, vm.categorias.value[parcial])

        // Entró una venta mientras faltaban las categorías.
        val filasDespues = listOf(CashDrawerRepository.TenderRow("CASH", 500))
        coEvery { repo.getTenderBreakdown(any(), any(), any()) } returns filasDespues
        coEvery { repo.getCategoriasDelCorte("s1", any()) } returns lista("Tacos", 500)
        vm.recargarParcialSiFalta(abierta)

        assertEquals(lista("Tacos", 500), vm.categorias.value[parcial])
        assertEquals(filasDespues, vm.desgloses.value[parcial]?.filas)

        vm.recargarParcialSiFalta(abierta) // ya están las dos: no se pide nada
        coVerify(exactly = 2) { repo.getCategoriasDelCorte("s1", any()) }
        coVerify(exactly = 2) { repo.getTenderBreakdown(any(), any(), any()) }
    }

    // MARK: - El papel no depende del SERVIDOR

    @Test fun `el corte cerrado imprime lo que ya se ve, sin preguntar otra vez`() {
        coEvery { repo.getCategoriasDelCorte("s1", any()) } returns lista("Tacos", 5_000)
        vm.loadCategorias(llave, "s1")

        imprimir()

        assertTrue(papeles.single().contains("Tacos"))
        coVerify(exactly = 1) { repo.getCategoriasDelCorte("s1", any()) }
    }

    @Test fun `P1 con las dos consultas colgadas el papel sale a los 3 segundos, no a los 6`() {
        coEvery { repo.getEndOfDayDe(any()) } coAnswers { CompletableDeferred<EndOfDaySummary?>().await() }
        coEvery { repo.getCategoriasDelCorte(any(), any()) } coAnswers { CompletableDeferred<VentasPorCategoria>().await() }

        imprimir()
        pasan(2_999)
        assertTrue("un milisegundo antes se sigue esperando", papeles.isEmpty())
        pasan(1)

        assertTrue(plano(papeles.single()).contains(CategoriasDelCorte.NO_DISPONIBLE_TICKET))
        assertTrue("el corte va completo", papeles.single().contains("Conteo real"))
        assertFalse(vm.isPrintingCorte.value)
    }

    @Test fun `si el desglose llega mientras el papel espera las categorias, sale en el papel`() {
        val desglose = CompletableDeferred<List<CashDrawerRepository.TenderRow>?>()
        coEvery { repo.getTenderBreakdown(any(), any(), any()) } coAnswers { desglose.await() }
        coEvery { repo.getCategoriasDelCorte(any(), any()) } coAnswers { delay(2_000); lista("Tacos", 5_000) }
        vm.loadTenderBreakdown(llave, cerrada.openedAt, cerrada.closedAt, "s1")

        imprimir(tenders = null)
        pasan(1_000)
        desglose.complete(listOf(CashDrawerRepository.TenderRow("CASH", 5_000)))
        pasan(1_000)

        assertTrue(papeles.single().contains("Tacos"))
        assertFalse(plano(papeles.single()).contains(CategoriasDelCorte.SIN_DESGLOSE))
    }

    @Test fun `P1 sin red o si truena la consulta el papel sale al momento`() {
        hayRed = false
        imprimir()
        coVerify(exactly = 0) { repo.getCategoriasDelCorte(any(), any()) }
        hayRed = true
        coEvery { repo.getCategoriasDelCorte(any(), any()) } throws IOException("se cayó")
        imprimir()

        assertEquals(2, papeles.size)
        papeles.forEach { assertTrue(plano(it).contains(CategoriasDelCorte.NO_DISPONIBLE_TICKET)) }
    }

    @Test fun `P1 si el usuario cambio de sucursal se pregunta por la de la caja`() {
        sucursalActiva = "otra-sucursal"
        imprimir()
        coVerify(exactly = 1) { repo.getCategoriasDelCorte("s1", VENUE_ID) }
    }

    @Test fun `el parcial imprime lo de este momento y no lo que estaba en pantalla`() {
        val parcial = llaveDelCorte(abierta)
        coEvery { repo.getCategoriasDelCorte("s1", any()) } returns lista("Vieja", 100)
        vm.loadCategorias(parcial, "s1")
        coEvery { repo.getCategoriasDelCorte("s1", any()) } returns lista("Fresca", 200)
        coEvery { repo.getTenderBreakdown(any(), any(), any()) } returns listOf(CashDrawerRepository.TenderRow("CASH", 200))

        vm.printPartialCorte(abierta, emptyList())

        assertTrue(papeles.single().contains("Fresca"))
        assertEquals("y la pantalla se pone igual que el papel", lista("Fresca", 200), vm.categorias.value[parcial])
    }

    @Test fun `si falla el desglose del parcial, el papel no toma el que habia en pantalla`() {
        coEvery { repo.getTenderBreakdown(any(), any(), any()) } returns listOf(CashDrawerRepository.TenderRow("CREDIT_CARD", 9_900))
        vm.loadTenderBreakdown(llaveDelCorte(abierta), abierta.openedAt, null, "s1")
        coEvery { repo.getTenderBreakdown(any(), any(), any()) } returns null

        vm.printPartialCorte(abierta, emptyList())

        assertFalse(papeles.single().contains("99.00"))
    }

    @Test fun `P1 a ciegas el parcial impreso no trae importes por categoria`() {
        puedeVerEsperado = false
        coEvery { repo.getCategoriasDelCorte("s1", any()) } returns lista("Tacos", 12_345)

        vm.printPartialCorte(abierta, emptyList())

        assertFalse(papeles.single().contains("123.45"))
        assertTrue(papeles.single().substringAfter("VENTAS POR CATEGORÍA").contains(CorteTicketBuilder.OCULTO_CIEGO))
    }
}
