package com.avoqado.pos.areatickets.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicket
import com.avoqado.pos.areatickets.data.AreaTicketArea
import com.avoqado.pos.areatickets.data.AreaTicketLine
import com.avoqado.pos.areatickets.data.AreaTicketModuleSettings
import com.avoqado.pos.areatickets.data.AreaTicketExternalSettlement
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.time.Duration
import java.time.Instant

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
    private var vence: String? = null
    private var emitido: Instant = Instant.now()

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
        val vm = abrirCobrar() // nadie cerró el aviso
        assertEquals("Se ve en la franja, sin tapar la pantalla", listOf("V1"), vm.state.value.enLaFranja)
        vm.issue(carrito()) {}

        assertEquals("V2", vm.state.value.pendingReprintCode)
        assertEquals("El del aviso no se repite en la franja", listOf("V1"), vm.state.value.enLaFranja)
        assertEquals(listOf("V1", "V2"), disco.almacen().valesSinPapel("v1"))
    }

    @Test
    fun `P1 si la reimpresion vuelve a fallar sale el aviso de siempre y nada se pierde`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        emitirYCerrarElAviso(vm)

        vm.reimprimirValeSinPapel()

        assertEquals("V1", vm.state.value.pendingReprintCode)
        assertTrue(vm.state.value.error.orEmpty().contains("V1"))
        assertEquals(listOf("V2"), vm.state.value.enLaFranja)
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

    // -- Codex r1 --------------------------------------------------------------------------------------------

    @Test
    fun `P1 r1-1 si el aparato no guarda el vale el carrito sigue y reintentar trae el mismo`() = runTest {
        val llaves = mutableListOf<String>()
        coEvery { repository.issue(any(), any()) } answers {
            llaves += secondArg<String>()
            if (llaves.size == 1) disco.acepta = false // el disco falla justo después de que el SERVIDOR creó el vale
            vale("V1")
        }
        hayImpresora = true
        val vm = abrirCobrar()
        var vacio = false

        vm.issue(carrito()) { vacio = true }

        assertEquals(VALE_NO_SE_GUARDO, vm.state.value.error)
        assertEquals("El carrito no se vacía", false, vacio)
        coVerify(exactly = 0) { printerService.printAreaTicket(any(), any(), any()) }

        disco.acepta = true
        vm.issue(carrito()) { vacio = true }
        assertTrue(vacio)
        assertEquals("La misma llave: el mismo vale", 1, llaves.toSet().size)
        assertEquals("Vale V1 emitido correctamente.", vm.state.value.message)
        assertEquals(emptyList<String>(), disco.almacen().valesSinPapel("v1"))
    }

    @Test
    fun `P1 r2-2 un vale que ya vencio no se imprime aunque el SERVIDOR todavia diga ISSUED`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        hayImpresora = true
        vence = java.time.Instant.now().minusSeconds(600).toString()

        vm.reimprimirValeSinPapel()

        assertEquals("El vale V1 ya está vencido: no se imprime.", vm.state.value.error)
        coVerify(exactly = 0) { printerService.printAreaTicket(any(), any(), any()) }
        assertEquals(emptyList<String>(), vm.state.value.enLaFranja)
    }

    @Test
    fun `P1 r2-3 si el papel salio y el disco no lo guardo la franja no lo vuelve a ofrecer`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        hayImpresora = true
        disco.acepta = false

        vm.reimprimirValeSinPapel()
        assertTrue(vm.state.value.message.orEmpty().contains("No lo reimprimas"))
        disco.acepta = true

        assertEquals(emptyList<String>(), vm.state.value.enLaFranja)
        vm.reimprimirValeSinPapel()
        coVerify(exactly = 1) { printerService.printAreaTicket(any(), any(), any()) }
    }

    @Test
    fun `P1 r2-5 el PDF de un vale ya cobrado no se prepara`() = runTest {
        val vm = abrirCobrar()
        vm.issue(carrito()) {}
        coEvery { repository.resolveCheckoutScan("V1") } answers { escaneo("V1", "PAID") }

        vm.preparePendingPdf()

        assertNull(vm.state.value.pdfExport)
        assertEquals("El vale V1 ya está cobrado: no se imprime.", vm.state.value.error)
        assertNull(vm.state.value.pendingReprintCode)
        assertEquals(emptyList<String>(), vm.state.value.enLaFranja)
    }

    @Test
    fun `P1 r2-6 un vale que la otra caja ya cobro sale de la franja`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        coEvery { repository.resolveCheckoutScan("V1") } answers {
            escaneo("V1").let { it.copy(ticket = it.ticket?.copy(externalSettlement = AreaTicketExternalSettlement("CONFIRMED"))) }
        }

        vm.revisarValesSinPapel()

        assertEquals(emptyList<String>(), vm.state.value.enLaFranja)
    }

    @Test
    fun `P1 r1-3 dos pantallas vivas - terminar una no suelta el vale de la otra`() = runTest {
        val vieja = abrirCobrar()
        emitirYCerrarElAviso(vieja)
        emitirYCerrarElAviso(vieja)
        hayImpresora = true
        val red = CompletableDeferred<Unit>()
        coEvery { repository.resolveCheckoutScan("V1") } coAnswers { red.await(); escaneo("V1") }
        vieja.reimprimirValeSinPapel() // V1, esperando al SERVIDOR

        val nueva = abrirCobrar()
        coEvery { printerService.printAreaTicket(match { it.areaTicketCode == "V2" }, any(), any()) } throws IOException("sin papel")
        disco.almacen().dejarAlFinalValeSinPapel("v1", "V1")
        nueva.reimprimirValeSinPapel() // V2, y no sale
        red.complete(Unit)

        assertEquals("V1 salió; V2 sigue", listOf("V2"), abrirCobrar().state.value.enLaFranja)
        assertEquals("V2", nueva.state.value.pendingReprintCode)
    }

    @Test
    fun `P1 r1-4 un disco que falla al abrirlo no vuelve a ofrecer el que si salio`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        emitirYCerrarElAviso(vm)
        hayImpresora = true
        coEvery { repository.resolveCheckoutScan("V1") } answers { disco.acepta = true; escaneo("V1") }
        disco.acepta = false

        vm.reimprimirValeSinPapel()

        assertEquals("Vale V1 reimpreso correctamente.", vm.state.value.message)
        assertEquals(listOf("V2"), abrirCobrar().state.value.enLaFranja)
    }

    @Test
    fun `P1 r1-5 Recuperar un vale que ya estaba en la franja lo quita al salir su papel`() = runTest {
        // La versión anterior guardaba el papel y soltaba la llave aparte: tras un cierre a medias quedan los dos.
        val almacen = disco.almacen()
        almacen.guardarIntentoDeVale("v1", "k1", intentoDeVale(carrito()))
        disco.valores["pendingAreaTicketPrintCode"] = "V1"
        disco.valores["pendingAreaTicketPrintVenueId"] = "v1"
        val vm = abrirCobrar()
        assertEquals(listOf("V1"), vm.state.value.enLaFranja)
        hayImpresora = true

        vm.recuperarValeSinConfirmar()

        assertEquals("Vale V1 recuperado.", vm.state.value.message)
        assertEquals(emptyList<String>(), abrirCobrar().state.value.enLaFranja)
    }

    @Test
    fun `P1 r1-6 si la revision ya lo quito, cerrar el aviso no lo regresa`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        val revision = CompletableDeferred<Unit>()
        var consultas = 0
        coEvery { repository.resolveCheckoutScan("V1") } coAnswers {
            if (++consultas == 1) { revision.await(); escaneo("V1", "PAID") } else throw IOException("sin red")
        }
        vm.revisarValesSinPapel()
        vm.reimprimirValeSinPapel() // pierde la conexión
        revision.complete(Unit) // «ya está cobrado»
        cerrarElAviso(vm)

        assertEquals(emptyList<String>(), vm.state.value.enLaFranja)
        assertEquals(emptyList<String>(), disco.almacen().valesSinPapel("v1"))
    }

    @Test
    fun `P2 r1-7 la franja no afirma que el papel no salio`() {
        assertEquals("El vale V1 está pendiente de impresión.", textoDeValesSinPapel(listOf("V1")))
        assertEquals("2 vales están pendientes de impresión.", textoDeValesSinPapel(listOf("V1", "V2")))
        assertNull(textoDeValesSinPapel(emptyList()))
    }

    @Test
    fun `P2 uno cuyo papel ya salio en otro aparato se quita solo`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        coEvery { repository.resolveCheckoutScan("V1") } answers { escaneo("V1").let { it.copy(ticket = it.ticket?.copy(printStatus = "PRINTED")) } }

        vm.revisarValesSinPapel()

        assertEquals(emptyList<String>(), vm.state.value.enLaFranja)
    }

    @Test
    fun `P2 un vale sin vencimiento de hace mas de un dia sale solo de la franja`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        emitido = Instant.now().minus(Duration.ofHours(25))
        atendidoHace(25)

        vm.revisarValesSinPapel()

        assertEquals(emptyList<String>(), vm.state.value.enLaFranja)
        assertNull("Sin avisar: nadie tiene que hacer nada", vm.state.value.error)
    }

    /** Emitido ayer, su papel falló apenas (se recuperó hoy, o hoy cerraron su aviso): la cajera todavía lo quiere. */
    @Test
    fun `P1 r3 un vale de ayer que alguien acaba de atender no se olvida`() = runTest {
        val vm = abrirCobrar()
        emitido = Instant.now().minus(Duration.ofHours(25))
        emitirYCerrarElAviso(vm)

        abrirCobrar().revisarValesSinPapel() // también tras cerrar la app
        vm.revisarValesSinPapel()

        assertEquals(listOf("V1"), vm.state.value.enLaFranja)
    }

    /** El que dejó la versión de hoy trae su sucursal pero no cuándo se atendió: manda cuándo se emitió. */
    @Test
    fun `P1 r4 el pendiente de la version anterior tambien se olvida a las 24 horas`() = runTest {
        disco.valores["pendingAreaTicketPrintCode"] = "V1"
        disco.valores["pendingAreaTicketPrintVenueId"] = "v1"
        emitido = Instant.now().minus(Duration.ofHours(25))
        val vm = abrirCobrar()

        vm.revisarValesSinPapel()

        assertEquals(emptyList<String>(), vm.state.value.enLaFranja)
        assertEquals(emptyList<String>(), disco.almacen().valesSinPapel("v1"))
    }

    @Test
    fun `P1 r3 si el vale que vuelve ya se cobro la venta se termina y no sale otro`() = runTest {
        for (cobrado in listOf("CONFIRMED", "DISCREPANCY")) {
            coEvery { repository.issue(any(), any()) } returns vale("V1").copy(externalSettlement = AreaTicketExternalSettlement(cobrado))
            val vm = abrirCobrar()
            var terminada = false

            vm.issue(carrito()) { terminada = true }

            assertTrue("$cobrado: el carrito no puede volver a emitirse", terminada)
            assertEquals("El vale V1 ya está cobrado: no se imprime.", vm.state.value.error)
            assertEquals(emptyList<String>(), vm.state.value.enLaFranja)
        }
    }

    @Test
    fun `P2 r3 cuando el disco vuelve a servir se quita el que ya salio`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        hayImpresora = true
        disco.acepta = false
        vm.reimprimirValeSinPapel()
        disco.acepta = true
        coEvery { repository.resolveCheckoutScan("V1") } answers { escaneo("V1").let { it.copy(ticket = it.ticket?.copy(printStatus = "PRINTED")) } }

        vm.revisarValesSinPapel()

        assertEquals("Al reabrir sin red no reaparece", emptyList<String>(), disco.almacen().valesSinPapel("v1"))
    }

    @Test
    fun `P2 el de hoy sigue, y si el dueno puso vencimiento manda el suyo`() = runTest {
        val vm = abrirCobrar()
        emitirYCerrarElAviso(vm)
        emitido = Instant.now().minus(Duration.ofHours(23))
        atendidoHace(23)
        vm.revisarValesSinPapel()
        assertEquals(listOf("V1"), vm.state.value.enLaFranja)

        emitido = Instant.now().minus(Duration.ofHours(25))
        atendidoHace(25)
        vence = Instant.now().plus(Duration.ofHours(10)).toString()
        vm.revisarValesSinPapel()
        assertEquals(listOf("V1"), vm.state.value.enLaFranja)
    }

    /** Lo que quedaría en disco si V1 se hubiera atendido por última vez hace [horas]. */
    private fun atendidoHace(horas: Long) {
        disco.valores["valesSinPapel_v1"] = "V1:${Instant.now().minus(Duration.ofHours(horas)).toEpochMilli()}"
    }

    private fun escaneo(codigo: String, estado: String = "ISSUED") =
        AreaTicketScanData(type = "AREA_TICKET", code = codigo, ticket = vale(codigo).copy(status = estado))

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
        issuedAt = emitido.toString(),
        expiresAt = vence,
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
