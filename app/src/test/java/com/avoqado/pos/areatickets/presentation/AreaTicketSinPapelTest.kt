package com.avoqado.pos.areatickets.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicket
import com.avoqado.pos.areatickets.data.AreaTicketArea
import com.avoqado.pos.areatickets.data.AreaTicketLine
import com.avoqado.pos.areatickets.data.AreaTicketModuleSettings
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.areatickets.data.AreaTicketScanData
import com.avoqado.pos.areatickets.data.AreaTicketSettingsData
import com.avoqado.pos.areatickets.data.AreaTicketTerminalCapabilities
import com.avoqado.pos.areatickets.data.ScaleIntegrationSettings
import com.avoqado.pos.core.data.local.DiscoDePrueba
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * hz:fb957f68:D2: el vale existe y su papel no salió. Cerrar el aviso con la X lo deja a la mano en «Cobrar» (franja con
 * «Reimprimir»), sin pisarse con el siguiente. Corre sobre el `SecureStorage` de verdad: lo que importa es qué queda en disco.
 */
class AreaTicketSinPapelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val disco = DiscoDePrueba(mutableMapOf("venueId" to "v1", "venueName" to "Quesería"))
    private val repository = mockk<AreaTicketRepository> { every { ajustesGuardados(any()) } returns null }
    private val printerService = mockk<PrinterService>()

    private var hayImpresora = false
    private var hayRed = true
    private val estados = mutableMapOf<String, String>()
    private var emitidos = 0

    @Before
    fun preparar() {
        ValesRevisadosEnEsteProceso.olvidar()
        coEvery { repository.settings() } returns ajustes()
        coEvery { repository.issue(any(), any()) } answers { vale("V${++emitidos}") }
        coEvery { repository.resolveCheckoutScan(any()) } answers {
            if (!hayRed) throw IOException("sin red")
            val codigo = firstArg<String>()
            AreaTicketScanData(type = "AREA_TICKET", code = codigo, ticket = vale(codigo))
        }
        coEvery { repository.recordPrint(any(), any(), any(), any(), any(), any()) } returns Unit
        coEvery { printerService.getDefaultPrinterWithHardwareFallback(PrinterRole.RECEIPT) } answers {
            if (hayImpresora) mockk<SavedPrinter>(relaxed = true) else null
        }
        coEvery { printerService.printAreaTicket(any(), any(), any()) } returns Unit
    }

    @Test
    fun `P1 tras la X el vale queda en la franja y se reimprime desde ahi`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)

        assertNull("La X cerró el aviso", vm.state.value.pendingReprintCode)
        assertEquals(listOf("V1"), vm.state.value.valesSinPapel)

        hayImpresora = true
        vm.reimprimirValeSinPapel()

        assertNull(vm.state.value.error)
        assertEquals("Vale V1 reimpreso correctamente.", vm.state.value.message)
        assertEquals(emptyList<String>(), vm.state.value.valesSinPapel)
        assertEquals("Al reabrir tampoco se ofrece", emptyList<String>(), abrirCobrar().state.value.valesSinPapel)
        assertNull(disco.almacen().pendingAreaTicketPrintCode)
    }

    @Test
    fun `P1 dos vales sin papel no se pisan y sobreviven a cerrar la app`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        emitirYCerrarElAviso(vm)
        assertEquals(listOf("V1", "V2"), vm.state.value.valesSinPapel)

        val otra = abrirCobrar()
        assertNull("Ya se cerró con la X: no vuelve a salir encima", otra.state.value.pendingReprintCode)
        assertEquals(listOf("V1", "V2"), otra.state.value.valesSinPapel)

        hayImpresora = true
        otra.reimprimirValeSinPapel()
        assertNull(otra.state.value.error)
        assertEquals(listOf("V2"), otra.state.value.valesSinPapel)
        otra.reimprimirValeSinPapel()
        assertEquals(emptyList<String>(), otra.state.value.valesSinPapel)
    }

    @Test
    fun `P1 si la app muere con el aviso abierto y se emite otro, el primero no se pierde`() = runTest {
        abrirCobrar().issue(carrito()) {}
        // Al reabrir desde otra pantalla nadie cerró el aviso: el pendiente sigue en disco y la emisión siguiente lo aparta.
        val vm = abrirCobrar()
        assertEquals("V1", vm.state.value.pendingReprintCode)
        vm.issue(carrito()) {}

        assertEquals("V2", disco.almacen().pendingAreaTicketPrintCode)
        assertEquals(listOf("V1"), disco.almacen().valesSinPapel("v1"))
    }

    @Test
    fun `P1 si la reimpresion vuelve a fallar sale el aviso de siempre y nada se pierde`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        emitirYCerrarElAviso(vm)

        vm.reimprimirValeSinPapel()

        assertEquals("V1", vm.state.value.pendingReprintCode)
        assertTrue(vm.state.value.error.orEmpty().contains("V1"))
        assertEquals(listOf("V2"), vm.state.value.valesSinPapel)
        cerrarElAviso(vm)
        assertEquals(listOf("V2", "V1"), vm.state.value.valesSinPapel)
        assertEquals(listOf("V2", "V1"), abrirCobrar().state.value.valesSinPapel)
    }

    @Test
    fun `P1 un vale vencido, cancelado o cobrado no se reimprime y sale de la franja`() = runTest {
        for (estado in listOf("EXPIRED", "CANCELLED", "PAID", "DELIVERED")) {
            estados.clear()
            val vm = abrirCobrar()
            emitirYCerrarElAviso(vm)
            val codigo = vm.state.value.valesSinPapel.single()
            estados[codigo] = estado
            hayImpresora = true

            vm.reimprimirValeSinPapel()

            assertTrue(estado, vm.state.value.error.orEmpty().contains("no se imprime"))
            assertNull(estado, vm.state.value.pendingReprintCode)
            assertEquals(estado, emptyList<String>(), abrirCobrar().state.value.valesSinPapel)
            hayImpresora = false
        }
        coVerify(exactly = 0) { printerService.printAreaTicket(any(), any(), any()) }
    }

    @Test
    fun `P2 al reimprimir la pantalla no dice que se emite otro vale`() = runTest {
        val vm = abrirCobrar()
        val dichos = mutableListOf<String>()
        hayImpresora = true
        coEvery { repository.recordPrint(any(), any(), any(), any(), any(), any()) } answers {
            dichos += vm.state.value.textoDeEspera
        }
        vm.issue(carrito()) {}
        hayImpresora = false
        emitirYCerrarElAviso(vm)
        dichos.removeAt(dichos.lastIndex)

        hayImpresora = true
        vm.reimprimirValeSinPapel()

        assertEquals(listOf("Emitiendo vale…", "Reimprimiendo vale…"), dichos)
        assertEquals("Al terminar vuelve a lo normal", "Emitiendo vale…", vm.state.value.textoDeEspera)
    }

    @Test
    fun `P2 al volver a Cobrar se quitan solos los que ya no sirven`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        emitirYCerrarElAviso(vm)
        estados["V1"] = "PAID"

        vm.revisarValesSinPapel()

        assertEquals(listOf("V2"), vm.state.value.valesSinPapel)
        assertEquals(listOf("V2"), disco.almacen().valesSinPapel("v1"))
        assertNull("Sin avisar: nadie tiene que hacer nada", vm.state.value.error)
    }

    @Test
    fun `P2 sin red la franja se queda y no sale ningun error por revisarla`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        hayRed = false

        vm.revisarValesSinPapel()

        assertEquals(listOf("V1"), vm.state.value.valesSinPapel)
        assertNull(vm.state.value.error)
    }

    @Test
    fun `P2 en otra sucursal no se ven los de esta y al volver siguen`() = runTest {
        emitirYCerrarElAviso(abrirCobrar())

        disco.valores["venueId"] = "v2"
        val enOtra = abrirCobrar()
        assertEquals(emptyList<String>(), enOtra.state.value.valesSinPapel)
        emitirYCerrarElAviso(enOtra)

        disco.valores["venueId"] = "v1"
        assertEquals(listOf("V1"), abrirCobrar().state.value.valesSinPapel)
    }

    private fun abrirCobrar() = AreaTicketOperationsViewModel(
        repository = repository,
        printerService = printerService,
        pdfGenerator = mockk(relaxed = true),
        secureStorage = disco.almacen(),
        comandaDispatcher = mockk(relaxed = true),
    )

    private fun emitirYCerrarElAviso(vm: AreaTicketOperationsViewModel) {
        vm.issue(carrito()) {}
        cerrarElAviso(vm)
    }

    private fun cerrarElAviso(vm: AreaTicketOperationsViewModel) {
        vm.dismissFeedback()
        vm.dismissPendingReprint()
    }

    private fun carrito() = CartState(
        items = listOf(CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Queso", unitPrice = 5500)),
    )

    private fun vale(codigo: String) = AreaTicket(
        id = "id-$codigo",
        code = codigo,
        status = estados[codigo] ?: "ISSUED",
        fulfillmentArea = AreaTicketArea(id = "a1", name = "Quesos", fulfillmentMode = "IMMEDIATE"),
        subtotal = "55.00",
        total = "55.00",
        issuedAt = "2026-12-29T20:32:00.000Z",
        lines = listOf(
            AreaTicketLine(
                id = "l1", clientLineId = "l1", productId = "p1", productNameSnapshot = "Queso", quantity = "1", unitPrice = "55.00", total = "55.00",
            ),
        ),
    )

    private fun ajustes() = AreaTicketSettingsData(
        venueId = "v1",
        areaTickets = AreaTicketModuleSettings(entitled = true, enabled = true),
        terminal = AreaTicketTerminalCapabilities(
            id = "terminal-1",
            name = "Quesos",
            fulfillmentArea = AreaTicketArea(id = "a1", name = "Quesos", fulfillmentMode = "IMMEDIATE"),
            canIssueAreaTickets = true,
            defaultWorkspace = "AREA_OPERATIONS",
        ),
        scaleIntegration = ScaleIntegrationSettings(entitled = false, enabled = false),
    )
}
