package com.avoqado.pos.printing.data

import com.avoqado.pos.printing.data.model.KitchenTicketData
import com.avoqado.pos.printing.data.model.PrinterConnectionType
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrinterInfo
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ComandaPrinterTest {

    private val printerService = mockk<PrinterService>(relaxed = true)
    private lateinit var comandaPrinter: ComandaPrinter

    private val cocinaPrinterInfo = PrinterInfo(
        id = "pr_cocina",
        name = "Cocina Printer",
        connectionType = "NETWORK",
        address = "192.168.1.50:9100",
    )
    private val barraPrinterInfo = PrinterInfo(
        id = "pr_barra",
        name = "Barra Printer",
        connectionType = "NETWORK",
        address = "192.168.1.51", // no explicit port -> default 9100
    )
    private val bluetoothPrinterInfo = PrinterInfo(
        id = "pr_bt",
        name = "Bluetooth Printer",
        connectionType = "BLUETOOTH",
        address = "AA:BB:CC:DD:EE:FF",
    )
    private val usbSpoolerPrinterInfo = PrinterInfo(
        id = "pr_usb",
        name = "USB Spooler Printer",
        connectionType = "USB_SPOOLER",
        address = "usb-spooler-1",
    )

    // POS_INTERNAL: la integrada del PROPIO aparato — sin dirección a propósito.
    // El server la registra con paperWidthMm 80 (su default); el ancho real lo pone el hardware.
    private val posInternalPrinterInfo = PrinterInfo(
        id = "pr_pos",
        name = "Integrada del punto",
        connectionType = "POS_INTERNAL",
        address = null,
    )
    private val cocinaStation = StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_cocina", copies = 1)
    private val barraStation = StationInfo(id = "st_barra", name = "Barra", printerId = "pr_barra", copies = 2)
    private val orphanStation = StationInfo(id = "st_orphan", name = "Postres", printerId = null)
    private val bluetoothStation = StationInfo(id = "st_bt", name = "Bluetooth Station", printerId = "pr_bt", copies = 1)
    private val usbSpoolerStation = StationInfo(id = "st_usb", name = "USB Station", printerId = "pr_usb", copies = 1)
    private val posInternalStation = StationInfo(id = "st_pos", name = "Barra integrada", printerId = "pr_pos", copies = 1)

    private val config = PrintConfig(
        printers = listOf(cocinaPrinterInfo, barraPrinterInfo, bluetoothPrinterInfo, usbSpoolerPrinterInfo, posInternalPrinterInfo),
        stations = listOf(cocinaStation, barraStation, orphanStation, bluetoothStation, usbSpoolerStation, posInternalStation),
    )

    private val integradaDelAparato = SavedPrinter(
        id = "internal",
        name = "Impresora integrada",
        connectionType = PrinterConnectionType.INTERNAL.value,
        address = "internal",
        paperWidthMm = 58,
    )

    private fun plan(stationId: String?, lines: List<ConsolidatedLine>) =
        TicketPlan(stationId = stationId, unrouted = stationId == null, lines = lines)

    private val tacoLine = ConsolidatedLine("Taco", 2, emptyList(), null, listOf("oi_1"))
    private val cervezaLine = ConsolidatedLine("Cerveza", 1, emptyList(), null, listOf("oi_2"))

    @Before
    fun setup() {
        comandaPrinter = ComandaPrinter(printerService)
    }

    // MARK: - resolve() — pure routing/target-resolution logic

    @Test
    fun `resolve picks the station's configured printer with parsed host and port`() {
        val resolved = comandaPrinter.resolve(
            plan("st_cocina", listOf(tacoLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
        )

        assertEquals("192.168.1.50", resolved.savedPrinter?.address)
        assertEquals(9100, resolved.savedPrinter?.port)
        assertEquals("Cocina", resolved.stationLabel)
        assertEquals(1, resolved.copies)
        assertEquals(listOf("Taco"), resolved.ticket.items.map { it.name })
        assertEquals("Cocina", resolved.ticket.stationName)
    }

    @Test
    fun `resolve la comanda de una estacion hereda el ajuste de impresora generica de la guardada con su misma direccion`() {
        // Codex r3, bloqueante 2: la misma china guardada en el aparato con el ajuste prendido y usada por una estación del panel.
        every { printerService.heredaCorregirAcentosYQr(match { it.address in setOf("192.168.1.50", "AA:BB:CC:DD:EE:FF") }) } returns true

        val red = comandaPrinter.resolve(plan("st_cocina", listOf(tacoLine)), config, orderNumber = "1", orderType = "En tienda")
        val bt = comandaPrinter.resolve(plan("st_bt", listOf(tacoLine)), config, orderNumber = "1", orderType = "En tienda")
        val otra = comandaPrinter.resolve(plan("st_barra", listOf(cervezaLine)), config, orderNumber = "1", orderType = "En tienda")

        assertTrue(red.savedPrinter!!.corregirAcentosYQr)
        assertTrue(bt.savedPrinter!!.corregirAcentosYQr)
        // Sin guardada con el ajuste en esa dirección: como siempre.
        assertFalse(otra.savedPrinter!!.corregirAcentosYQr)
    }

    @Test
    fun `resolve defaults to port 9100 when the printer address has none`() {
        val resolved = comandaPrinter.resolve(
            plan("st_barra", listOf(cervezaLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
        )

        assertEquals("192.168.1.51", resolved.savedPrinter?.address)
        assertEquals(9100, resolved.savedPrinter?.port)
        assertEquals(2, resolved.copies) // station copies = 2
    }

    @Test
    fun `resolve returns null printer for the unrouted bucket and labels SIN ESTACION`() {
        val resolved = comandaPrinter.resolve(
            plan(null, listOf(tacoLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
        )

        assertNull(resolved.savedPrinter)
        assertEquals("SIN ESTACIÓN", resolved.stationLabel)
        assertEquals("SIN ESTACIÓN", resolved.ticket.stationName)
    }

    @Test
    fun `resolve returns null printer for a station with no printer assigned but keeps its name`() {
        val resolved = comandaPrinter.resolve(
            plan("st_orphan", listOf(tacoLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
        )

        assertNull(resolved.savedPrinter)
        assertEquals("Postres", resolved.stationLabel) // NOT "SIN ESTACIÓN" — station is known, just unwired
    }

    @Test
    fun `resolve falls back to SIN ESTACION for a stationId not present in the config (deleted station)`() {
        val resolved = comandaPrinter.resolve(
            plan("st_deleted", listOf(tacoLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
        )

        assertNull(resolved.savedPrinter)
        assertEquals("SIN ESTACIÓN", resolved.stationLabel)
    }

    // MARK: - printComandas() — orchestration against a mocked PrinterService

    @Test
    fun `printComandas prints each routed plan to its own resolved printer`() = runTest {
        val plans = listOf(
            plan("st_cocina", listOf(tacoLine)),
            plan("st_barra", listOf(cervezaLine)),
        )
        val printerSlots = mutableListOf<SavedPrinter>()
        coEvery { printerService.printKitchenTicket(any(), capture(printerSlots)) } returns Unit

        comandaPrinter.printComandas(plans, config, orderNumber = "9999")

        // Cocina: 1 copy, Barra: 2 copies (station.copies)
        assertEquals(3, printerSlots.size)
        assertTrue(printerSlots.any { it.address == "192.168.1.50" })
        assertEquals(2, printerSlots.count { it.address == "192.168.1.51" })
    }

    @Test
    fun `printComandas falls back the unrouted plan to the default KITCHEN printer`() = runTest {
        val fallback = SavedPrinter(
            id = "default-kitchen",
            name = "Default Kitchen",
            connectionType = "wifi",
            address = "10.0.0.5",
            port = 9100,
        )
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns fallback
        val ticketSlot = mutableListOf<KitchenTicketData>()
        coEvery { printerService.printKitchenTicket(capture(ticketSlot), fallback) } returns Unit

        comandaPrinter.printComandas(listOf(plan(null, listOf(tacoLine))), config, orderNumber = "9999")

        coVerify(exactly = 1) { printerService.printKitchenTicket(any(), fallback) }
        assertEquals("SIN ESTACIÓN", ticketSlot.first().stationName)
    }

    @Test
    fun `printComandas skips a plan with no resolvable printer and no default KITCHEN printer, without crashing`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns null

        comandaPrinter.printComandas(listOf(plan(null, listOf(tacoLine))), config, orderNumber = "9999")

        coVerify(exactly = 0) { printerService.printKitchenTicket(any(), any()) }
    }

    @Test
    fun `printComandas keeps printing remaining plans when one plan's printer throws`() = runTest {
        val goodTicketSlot = mutableListOf<KitchenTicketData>()
        coEvery { printerService.printKitchenTicket(any(), match { it.address == "192.168.1.50" }) } throws
            RuntimeException("printer offline")
        coEvery { printerService.printKitchenTicket(capture(goodTicketSlot), match { it.address == "192.168.1.51" }) } returns Unit

        val plans = listOf(
            plan("st_cocina", listOf(tacoLine)), // will throw
            plan("st_barra", listOf(cervezaLine)), // must still print
        )

        comandaPrinter.printComandas(plans, config, orderNumber = "9999")

        // Barra (2 copies) still printed despite Cocina failing
        assertEquals(2, goodTicketSlot.size)
    }

    /**
     * D661 · Ruling 50: el «no» del permiso del primer byte no es una impresora caída. El trabajo entero se suelta —ninguna otra estación
     * recibe nada— y no llega a «la libreta» (que le avisaría al gerente «no salió» de una comanda que la siguiente vuelta sí saca).
     */
    @Test
    fun `R3 Family 3 a refused first byte drops the whole job and reports nothing to the libreta`() = runTest {
        coEvery { printerService.printKitchenTicket(any(), any()) } throws PermisoParaImprimirVencido()
        val libreta = mockk<ReporteDeComandas>(relaxed = true)
        val reintento = ReintentoDeComanda(comandaPrinter, esperar = { }, reporteDeComandas = libreta)
        val plans = listOf(plan("st_cocina", listOf(tacoLine)), plan("st_barra", listOf(cervezaLine)))

        val error = runCatching {
            reintento.insistir(plans, config, "T-1", "Para recoger", null, emptyMap(), maxIntentos = 1, venueId = "v1", orderId = "o1")
        }.exceptionOrNull()

        assertTrue("se suelta, no es «no salió»: $error", error is PermisoParaImprimirVencido)
        coVerify(exactly = 1) { printerService.printKitchenTicket(any(), any()) }
        coVerify(exactly = 0) { libreta.reportar(any(), any(), any(), any(), any(), any(), any()) }
    }

    // MARK: - Bluetooth / unsupported-transport connectionType mapping

    @Test
    fun `resolve maps a BLUETOOTH station printer to a Bluetooth SavedPrinter with the MAC intact`() {
        val resolved = comandaPrinter.resolve(
            plan("st_bt", listOf(tacoLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
        )

        // Regression guard: a MAC contains ':' — must NOT be run through the host:port
        // parser used for NETWORK printers, or it would get truncated/corrupted.
        assertEquals(PrinterConnectionType.BLUETOOTH, resolved.savedPrinter?.connectionTypeEnum)
        assertEquals("AA:BB:CC:DD:EE:FF", resolved.savedPrinter?.address)
        assertNull(resolved.savedPrinter?.port)
    }

    @Test
    fun `printComandas prints the Bluetooth station using the SavedPrinter's MAC as-is`() = runTest {
        val printerSlots = mutableListOf<SavedPrinter>()
        coEvery { printerService.printKitchenTicket(any(), capture(printerSlots)) } returns Unit

        comandaPrinter.printComandas(listOf(plan("st_bt", listOf(tacoLine))), config, orderNumber = "9999")

        assertEquals(1, printerSlots.size)
        assertEquals(PrinterConnectionType.BLUETOOTH, printerSlots.first().connectionTypeEnum)
        assertEquals("AA:BB:CC:DD:EE:FF", printerSlots.first().address)
    }

    @Test
    fun `resolve returns null for an unsupported connectionType like USB_SPOOLER`() {
        val resolved = comandaPrinter.resolve(
            plan("st_usb", listOf(tacoLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
        )

        assertNull(resolved.savedPrinter)
        // Station is known, so it keeps its real name (not the unrouted "SIN ESTACIÓN" bucket).
        assertEquals("USB Station", resolved.stationLabel)
    }

    @Test
    fun `printComandas skips a USB_SPOOLER station and still prints the other stations`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns null
        val printerSlots = mutableListOf<SavedPrinter>()
        coEvery { printerService.printKitchenTicket(any(), capture(printerSlots)) } returns Unit

        val plans = listOf(
            plan("st_usb", listOf(tacoLine)), // unsupported transport, no default configured -> skipped
            plan("st_cocina", listOf(tacoLine)), // must still print
        )

        comandaPrinter.printComandas(plans, config, orderNumber = "9999")

        assertEquals(1, printerSlots.size)
        assertEquals("192.168.1.50", printerSlots.first().address)
    }

    // MARK: - POS_INTERNAL — la comanda sale en el aparato que cobró
    // Caso real (Testarudo, 2026-08-31): la estación Barra apuntaba a una impresora
    // NETWORK con la IP del propio Sunmi y las comandas de barra morían en silencio.

    @Test
    fun `resolve maps a POS_INTERNAL station printer to this device's integrated printer`() {
        val resolved = comandaPrinter.resolve(
            plan("st_pos", listOf(cervezaLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
            internalPrinter = integradaDelAparato,
        )

        assertEquals(PrinterConnectionType.INTERNAL, resolved.savedPrinter?.connectionTypeEnum)
        // El ancho lo manda el HARDWARE (58), no el default del server (80): ESC/POS de
        // 80 columnas en un cabezal de 58 sale con las líneas cortadas.
        assertEquals(58, resolved.savedPrinter?.paperWidthMm)
        assertTrue(resolved.savedPrinter?.hasRole(PrinterRole.KITCHEN) == true)
        assertEquals("Barra integrada", resolved.stationLabel)
        assertEquals("Barra integrada", resolved.ticket.stationName)
    }

    @Test
    fun `resolve returns null for POS_INTERNAL when this device has no integrated printer`() {
        // internalPrinter = null (default): una T3 sin cabezal, o un aparato ajeno.
        val resolved = comandaPrinter.resolve(
            plan("st_pos", listOf(cervezaLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
        )

        assertNull(resolved.savedPrinter)
        // La estación se conoce: conserva su nombre para que el fallback lo imprima en el ticket.
        assertEquals("Barra integrada", resolved.stationLabel)
    }

    @Test
    fun `printComandas prints a POS_INTERNAL station on the device's integrated printer`() = runTest {
        coEvery { printerService.internalPrinterForRouting() } returns integradaDelAparato
        val printerSlots = mutableListOf<SavedPrinter>()
        coEvery { printerService.printKitchenTicket(any(), capture(printerSlots)) } returns Unit

        comandaPrinter.printComandas(listOf(plan("st_pos", listOf(cervezaLine))), config, orderNumber = "9999")

        assertEquals(1, printerSlots.size)
        assertEquals(PrinterConnectionType.INTERNAL, printerSlots.first().connectionTypeEnum)
    }

    @Test
    fun `printComandas falls back a POS_INTERNAL station to the default KITCHEN printer on a device with no head`() = runTest {
        coEvery { printerService.internalPrinterForRouting() } returns null
        val fallback = SavedPrinter(
            id = "default-kitchen",
            name = "Default Kitchen",
            connectionType = "wifi",
            address = "10.0.0.5",
            port = 9100,
        )
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns fallback

        comandaPrinter.printComandas(listOf(plan("st_pos", listOf(cervezaLine))), config, orderNumber = "9999")

        coVerify(exactly = 1) { printerService.printKitchenTicket(any(), fallback) }
    }

    /**
     * El Result NOMBRA las estaciones cuya comanda no salió — sin nombres, el aviso al
     * cajero sólo podría decir "algo falló" y nadie sabría qué impresora revisar.
     */
    @Test
    fun `Result nombra las estaciones cuya comanda no salio, separando fallo de salto`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns null
        coEvery { printerService.printKitchenTicket(any(), match { it.address == "192.168.1.50" }) } throws
            RuntimeException("printer offline")

        val result = comandaPrinter.printComandas(
            listOf(
                plan("st_cocina", listOf(tacoLine)), // la impresora truena → failed
                plan("st_usb", listOf(cervezaLine)), // transporte no servible, sin default → skipped
            ),
            config,
            orderNumber = "9999",
        )

        assertEquals(listOf("Cocina"), result.failedStations)
        assertEquals(listOf("USB Station"), result.skippedStations)
        // D28: el saltado también por PLAN (un nombre como «SIN ESTACIÓN» puede repetirse).
        assertEquals(listOf("st_usb"), result.skippedPlans.map { it.stationId })
        assertEquals(listOf("st_cocina"), result.failedPlans.map { it.stationId })
        assertEquals(0, result.printed)
    }

    /**
     * El Result trae el NOMBRE de la estación desde siempre, pero con un nombre no se puede
     * reintentar — hace falta el PLAN. Sólo el plan cuya impresora TRONÓ vale la pena
     * reintentar.
     */
    @Test
    fun `un plan cuya impresora truena queda en failedPlans para poder reintentarlo`() = runTest {
        coEvery { printerService.printKitchenTicket(any(), match { it.address == "192.168.1.50" }) } throws
            RuntimeException("printer offline")
        coEvery { printerService.printKitchenTicket(any(), match { it.address == "192.168.1.51" }) } returns Unit

        val planCocina = plan("st_cocina", listOf(tacoLine))
        val planBarra = plan("st_barra", listOf(cervezaLine))

        val resultado = comandaPrinter.printComandas(
            plans = listOf(planCocina, planBarra),
            config = config,
            orderNumber = "ORD-1",
        )

        assertEquals(listOf(planCocina), resultado.failedPlans)
        assertEquals(listOf("Cocina"), resultado.failedStations)
    }

    /**
     * Un plan SALTADO (sin impresora resoluble ni default de cocina) no tronó nada — no hay
     * impresora que reintentar. Si entrara a failedPlans, la política de reintento insistiría
     * contra la nada.
     */
    @Test
    fun `un plan SIN impresora resoluble NO entra a failedPlans (reintentar no la inventa)`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns null

        val planSinEstacion = plan(null, listOf(tacoLine))

        val resultado = comandaPrinter.printComandas(
            plans = listOf(planSinEstacion),
            config = config,
            orderNumber = "ORD-2",
        )

        assertEquals(emptyList<TicketPlan>(), resultado.failedPlans)
        assertEquals(1, resultado.skippedNoPrinter)
    }

    /** La consulta a la integrada es PEREZOSA: un venue sin impresora POS_INTERNAL no paga el bind. */
    @Test
    fun `printComandas does not query the integrated printer when no POS_INTERNAL printer exists in the config`() = runTest {
        val configSinPosInternal = PrintConfig(
            printers = listOf(cocinaPrinterInfo),
            stations = listOf(cocinaStation),
        )
        coEvery { printerService.printKitchenTicket(any(), any()) } returns Unit

        comandaPrinter.printComandas(listOf(plan("st_cocina", listOf(tacoLine))), configSinPosInternal, orderNumber = "9999")

        coVerify(exactly = 0) { printerService.internalPrinterForRouting() }
    }

    // MARK: - Combos en la comanda (founder 2026-08-18, patrón Fudo)

    /**
     * El caso que de verdad cuesta: un combo cuyos productos se reparten entre
     * cocina y barra. Cada estación tiene que encabezar SUS productos con el
     * nombre del combo — si sólo lo llevara una, la otra prepara a ciegas.
     */
    @Test
    fun `resolve headers each station's products with the combo they belong to`() {
        val comboNames = mapOf("oi_1" to "Combo del día", "oi_2" to "Combo del día")

        val cocina = comandaPrinter.resolve(
            plan("st_cocina", listOf(tacoLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
            comboNames = comboNames,
        )
        val barra = comandaPrinter.resolve(
            plan("st_barra", listOf(cervezaLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
            comboNames = comboNames,
        )

        assertEquals(listOf("Combo del día", "Taco"), cocina.ticket.items.map { it.name })
        assertEquals(listOf("Combo del día", "Cerveza"), barra.ticket.items.map { it.name })
        assertTrue(cocina.ticket.items.first().isComboHeader)
        assertTrue(cocina.ticket.items.last().isComboComponent)
        assertEquals(2, cocina.ticket.items.last().quantity) // la cantidad del producto, intacta
    }

    /** REGRESIÓN: sin combos la comanda sale EXACTAMENTE igual que siempre. */
    @Test
    fun `resolve without combo names produces todays comanda untouched`() {
        val resolved = comandaPrinter.resolve(
            plan("st_cocina", listOf(tacoLine, cervezaLine)),
            config,
            orderNumber = "1234",
            orderType = "En tienda",
        )

        assertEquals(listOf("Taco", "Cerveza"), resolved.ticket.items.map { it.name })
        assertTrue(resolved.ticket.items.none { it.isComboHeader || it.isComboComponent })
    }

    // MARK: - P1 #4 (auditoría de Codex, 2026-09-07): las copias se cuentan una a una

    private val cocinaDosCopias = PrintConfig(
        printers = listOf(cocinaPrinterInfo),
        stations = listOf(StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_cocina", copies = 2)),
    )

    /**
     * Una estación de 2 copias: sale la primera y truena la segunda (se acabó el papel). El
     * reintento imprimía el plan COMPLETO, así que reponer el rollo entregaba las dos otra vez
     * — 3 copias donde debían ir 2. Ahora el resultado dice cuántas FALTAN.
     */
    @Test
    fun `P1 si falla la segunda copia, el resultado dice que falta UNA, no dos`() = runTest {
        var copiasIntentadas = 0
        coEvery { printerService.printKitchenTicket(any(), any()) } coAnswers {
            copiasIntentadas++
            if (copiasIntentadas == 2) throw RuntimeException("sin papel")
        }

        val resultado = comandaPrinter.printComandas(
            listOf(plan("st_cocina", listOf(tacoLine))), cocinaDosCopias, "1234",
        )

        assertEquals("se intentaron las 2 copias", 2, copiasIntentadas)
        assertEquals("falta UNA copia, no el plan entero", mapOf<String?, Int>("st_cocina" to 1), resultado.copiasPendientes)
    }

    @Test
    fun `hojas cuenta la copia que salio aunque la segunda truene`() = runTest {
        var copiasIntentadas = 0
        coEvery { printerService.printKitchenTicket(any(), any()) } coAnswers {
            copiasIntentadas++
            if (copiasIntentadas == 2) throw RuntimeException("sin papel")
        }

        val resultado = comandaPrinter.printComandas(
            listOf(plan("st_cocina", listOf(tacoLine))), cocinaDosCopias, "1234",
        )

        assertEquals("el plan no se completo", 0, resultado.printed)
        assertEquals("pero ya hay una hoja en la cocina", 1, resultado.hojas)
    }

    /**
     * Y el reintento las honra: pasando «falta 1», se imprime UNA sola — no las dos de la
     * configuración. Sin esto, el arreglo de arriba sería un dato que nadie usa.
     */
    @Test
    fun `P1 al reintentar con copias pendientes se imprime solo lo que falta`() = runTest {
        var copiasImpresas = 0
        coEvery { printerService.printKitchenTicket(any(), any()) } coAnswers { copiasImpresas++ }

        comandaPrinter.printComandas(
            listOf(plan("st_cocina", listOf(tacoLine))), cocinaDosCopias, "1234",
            copiasPendientes = mapOf<String?, Int>("st_cocina" to 1),
        )

        assertEquals("reimprimió las 2 copias en vez de la que faltaba", 1, copiasImpresas)
    }

    // MARK: - hz:d97109a2:D3: un negocio sin estaciones de cocina y con varias impresoras de cocina en la caja

    private fun deCocina(id: String, automatica: Boolean = true) = SavedPrinter(
        id = id, name = "Impresora $id", connectionType = "wifi", address = "10.0.0.$id", port = 9100,
        roles = listOf(PrinterRole.KITCHEN.value), autoPrintKitchenTickets = automatica,
    )

    private fun guardadas(vararg impresoras: SavedPrinter) {
        every { printerService.getPrinters(PrinterRole.KITCHEN) } returns impresoras.toList()
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns impresoras.firstOrNull()
    }

    /** Las hojas que salen, por impresora; las de [truenan] no contestan. */
    private fun papeles(vararg truenan: String): MutableList<Pair<String, KitchenTicketData>> {
        val salieron = mutableListOf<Pair<String, KitchenTicketData>>()
        coEvery { printerService.printKitchenTicket(any(), any()) } coAnswers {
            val impresora = secondArg<SavedPrinter>()
            if (impresora.id in truenan) throw RuntimeException("no contesta")
            salieron += impresora.id to firstArg()
        }
        return salieron
    }

    private val sinRuta = plan(null, listOf(tacoLine))

    @Test
    fun `D3 sin estaciones la comanda sale en todas las impresoras de cocina y se titula COCINA`() = runTest {
        guardadas(deCocina("1"), deCocina("2"))
        val salieron = papeles()

        val r = comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234")

        assertEquals(listOf("1", "2"), salieron.map { it.first })
        // Sin nombre de estación el papel se titula «COCINA», como el del mostrador sin tiempos.
        assertTrue(salieron.all { it.second.stationName == null })
        assertEquals(2, r.attempted)
        assertEquals(2, r.printed)
    }

    @Test
    fun `D3 con una sola impresora de cocina el plan no cambia`() = runTest {
        guardadas(deCocina("1"))
        papeles("1")

        val r = comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234")

        assertEquals(listOf(sinRuta), r.failedPlans)
        assertEquals(listOf("Cocina"), r.failedStations)
    }

    @Test
    fun `D3 una estacion sin comanda no cuenta como cocina`() = runTest {
        guardadas(deCocina("1"), deCocina("2"))
        val salieron = papeles()
        val soloTienda = PrintConfig(stations = listOf(StationInfo(id = "t", name = "Tienda", sendsComanda = false)))

        comandaPrinter.printComandas(listOf(sinRuta), soloTienda, "1234")

        assertEquals(listOf("1", "2"), salieron.map { it.first })
    }

    /** Cada hoja lleva el pedido completo, o no se reparte (Codex r2 #1). */
    @Test
    fun `D3 si algo va a una estacion sin comanda no se reparte, como hasta hoy`() = runTest {
        guardadas(deCocina("1"), deCocina("2"))
        val salieron = papeles()
        val soloTienda = PrintConfig(stations = listOf(StationInfo(id = "t", name = "Tienda", sendsComanda = false)))

        comandaPrinter.printComandas(listOf(plan("t", listOf(tacoLine)), sinRuta), soloTienda, "1234")

        assertEquals(listOf("1", "1"), salieron.map { it.first })
    }

    @Test
    fun `D3 con estaciones lo sin ruta sigue saliendo en una sola y marcado`() = runTest {
        guardadas(deCocina("1"), deCocina("2"))
        val salieron = papeles()

        comandaPrinter.printComandas(listOf(sinRuta), config, "1234")

        assertEquals(listOf("1"), salieron.map { it.first })
        assertEquals("SIN ESTACIÓN", salieron.single().second.stationName)
    }

    @Test
    fun `D3 la que no imprime comandas sola no se agrega, y la primera sale como siempre`() = runTest {
        guardadas(deCocina("1", automatica = false), deCocina("2"), deCocina("3", automatica = false))
        val salieron = papeles()

        comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234")

        assertEquals(listOf("1", "2"), salieron.map { it.first })
    }

    @Test
    fun `D3 si una truena la otra si sale, se dice cual fallo y el reintento solo va a esa`() = runTest {
        guardadas(deCocina("1"), deCocina("2"))
        papeles("2")

        val r = comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234")

        assertEquals(1, r.printed)
        assertEquals(listOf("Impresora 2"), r.failedStations)

        val segunda = papeles()
        val r2 = comandaPrinter.printComandas(r.failedPlans, PrintConfig(), "1234", copiasPendientes = r.copiasPendientes)

        assertEquals("la que ya salió no se repite", listOf("2"), segunda.map { it.first })
        assertEquals(emptyList<TicketPlan>(), r2.failedPlans)
    }

    /** Codex r1 #1 de D6: la impresora tronó y la app ya aprendió su dirección nueva. Es el mismo aparato: el tiempo siguiente espera. */
    @Test
    fun `P1 D6 una impresora ocupada lo sigue estando aunque cambie de direccion o la use otra estacion`() = runTest {
        guardadas(deCocina("1"))
        papeles("1")
        val caidas = comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234").impresorasCaidas

        for (misma in listOf(deCocina("1").copy(address = "10.0.0.77"), deCocina("1").copy(id = "otro registro"))) {
            guardadas(misma)
            val salieron = papeles()
            val r = comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234", ocupadas = caidas)
            assertEquals(emptyList<String>(), salieron.map { it.first })
            assertEquals(1, r.detenidos.size)
        }
        guardadas(deCocina("2"))
        val salieron = papeles()
        comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234", ocupadas = caidas)
        assertEquals("otro aparato no espera", listOf("2"), salieron.map { it.first })
    }

    @Test
    fun `D3 si el panel agrega una estacion antes del reintento, la hoja sale en la que faltaba`() = runTest {
        guardadas(deCocina("1"), deCocina("2"))
        papeles("2")
        val r = comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234")

        val segunda = papeles()
        comandaPrinter.printComandas(r.failedPlans, config, "1234", copiasPendientes = r.copiasPendientes)

        assertEquals(listOf("2"), segunda.map { it.first })
    }

    @Test
    fun `D3 si la que falto ya se quito de la caja, sale una hoja en la primera de cocina`() = runTest {
        guardadas(deCocina("1"), deCocina("2"))
        papeles("2")
        val r = comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234")

        guardadas(deCocina("1"), deCocina("3"))
        val segunda = papeles()
        comandaPrinter.printComandas(r.failedPlans, PrintConfig(), "1234", copiasPendientes = r.copiasPendientes)

        assertEquals(listOf("1"), segunda.map { it.first })
        // Codex r7 #2: la 1 ya tiene su hoja; ésta no puede parecer un pedido nuevo. La que ya dice «ATRASADA» se queda como está.
        assertEquals(listOf("\u0001ATRASADA · era de otra impresora"), segunda.single().second.encabezado)
        val conHora = listOf("\u0001ATRASADA · se pidió a las 14:07")
        comandaPrinter.printComandas(r.failedPlans, PrintConfig(), "1234", copiasPendientes = r.copiasPendientes, encabezado = conHora)
        assertEquals(conHora, segunda.last().second.encabezado)
    }

    /** hz:ffa5d034:D2 (Codex r6 #1 y r7 #1): la misma hoja se les debe a la 1 y a la 2, y al reabrir ya no están las mismas impresoras. */
    @Test
    fun `P1 la hoja de una impresora que quitaron sale una sola vez en la que le toca`() = runTest {
        val seDebe = listOf("1", "2").map { sinRuta.copy(stationId = "impresora:$it") }
        suspend fun salenCon(vararg quedan: String, truenan: Array<String> = emptyArray()): Pair<List<String>, List<String?>> {
            guardadas(*quedan.map { deCocina(it) }.toTypedArray())
            val salieron = papeles(*truenan)
            val r = comandaPrinter.printComandas(seDebe, PrintConfig(), "1234")
            return salieron.map { it.first } to r.failedPlans.map { it.stationId }
        }

        assertEquals("cada una la suya", listOf("1", "2") to emptyList<String?>(), salenCon("1", "2"))
        assertEquals("la que queda, una vez", listOf("2") to emptyList<String?>(), salenCon("2"))
        assertEquals("quitaron las dos y pusieron otra", listOf("3") to emptyList<String?>(), salenCon("3"))
        assertEquals(
            "la 1 cae en la 3, que no tenía hoja: no se pierde aunque la 2 siga apagada",
            listOf("3") to listOf<String?>("impresora:2"), salenCon("3", "2", truenan = arrayOf("2")),
        )
    }

    /** Codex r8 #2: sin ninguna impresora al empezar, la que dan de alta a medio intento espera al siguiente: no recibe las dos hojas. */
    @Test
    fun `P1 la impresora que llega a medio intento no recibe las hojas de las dos que quitaron`() = runTest {
        every { printerService.getPrinters(PrinterRole.KITCHEN) } returns emptyList()
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns deCocina("3")
        val salieron = papeles()

        val r = comandaPrinter.printComandas(listOf("1", "2").map { sinRuta.copy(stationId = "impresora:$it") }, PrintConfig(), "1234")

        assertEquals(emptyList<String>(), salieron.map { it.first })
        assertEquals("las dos se siguen debiendo", 2, r.skippedPlans.size)
    }

    /** Codex r7 #1: quitan la 2 mientras la 1 imprime. Lo que se decidió al empezar el intento se queda: la 1 no recibe dos. */
    @Test
    fun `P1 quitar una impresora a medio intento no le manda su hoja a la otra`() = runTest {
        guardadas(deCocina("1"), deCocina("2"))
        val salieron = mutableListOf<String>()
        coEvery { printerService.printKitchenTicket(any(), any()) } coAnswers {
            salieron += secondArg<SavedPrinter>().id
            guardadas(deCocina("1"))
        }

        comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234")

        assertEquals(listOf("1", "2"), salieron)
    }

    /** Guardado en la libreta por la versión anterior: sin estación y con su copia pendiente. Actualizar no lo multiplica. */
    @Test
    fun `D3 un pendiente de la version anterior sigue pidiendo una sola hoja`() = runTest {
        guardadas(deCocina("1"), deCocina("2"))
        val salieron = papeles()

        comandaPrinter.printComandas(listOf(sinRuta), PrintConfig(), "1234", copiasPendientes = mapOf(null to 1))

        assertEquals(listOf("1"), salieron.map { it.first })
    }

    // MARK: - Etapa 3 del KDS (3.4): papel de RESPALDO de una estación «sólo pantalla»

    private val barraSoloPantalla = StationInfo(id = "st_barra_sp", name = "Barra", printerId = null, hasKitchenDisplay = true)
    private val configConRespaldo = PrintConfig(
        printers = listOf(cocinaPrinterInfo),
        stations = listOf(cocinaStation, barraSoloPantalla.copy(respaldoLocal = true)),
        defaultStationId = "st_cocina",
    )
    private val impresoraDeLaCaja = SavedPrinter(id = "caja", name = "Caja", connectionType = "wifi", address = "10.0.0.9", port = 9100)

    @Test
    fun `P1 el respaldo sale en la impresora de la estacion default con encabezado RESPALDO`() {
        val r = comandaPrinter.resolve(plan("st_barra_sp", listOf(tacoLine)), configConRespaldo, orderNumber = "1234", orderType = "En tienda")

        assertEquals("192.168.1.50", r.savedPrinter?.address)
        assertEquals("Barra", r.stationLabel)
        assertEquals("RESPALDO · Barra · pantalla sin conexión", r.ticket.stationName)
        assertTrue(r.deRespaldo)
    }

    /** hz:15ec4b14:D25: sale donde salió el respaldo, sin decir que la pantalla está sin conexión. */
    @Test
    fun `CAMBIO LA NOTA de una estacion solo pantalla sale en papel con el nombre de la estacion`() {
        val nota = tacoLine.copy(productName = "sin nuez", orderItemIds = listOf(com.avoqado.pos.core.domain.printing.RENGLON_DE_NOTA + "o1"))
        val r = comandaPrinter.resolve(plan("st_barra_sp", listOf(nota)), configConRespaldo, orderNumber = "1234", orderType = "Mesa 4 · CAMBIÓ LA NOTA")

        assertEquals("192.168.1.50", r.savedPrinter?.address)
        assertEquals("Barra", r.ticket.stationName)
    }

    @Test
    fun `sin marca de respaldo la estacion sin impresora se resuelve como hoy`() {
        val sinMarca = configConRespaldo.copy(stations = listOf(cocinaStation, barraSoloPantalla))
        val r = comandaPrinter.resolve(plan("st_barra_sp", listOf(tacoLine)), sinMarca, orderNumber = "1234", orderType = "En tienda")

        assertNull(r.savedPrinter)
        assertEquals("Barra", r.ticket.stationName)
        assertFalse(r.deRespaldo)
    }

    @Test
    fun `P1 sin impresora en la default ni cocina local el respaldo sale en la caja`() = runTest {
        val sinImpresoraEnLaDefault = configConRespaldo.copy(printers = emptyList())
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns null
        every { printerService.getDefaultPrinter(PrinterRole.RECEIPT) } returns impresoraDeLaCaja

        val r = comandaPrinter.printComandas(listOf(plan("st_barra_sp", listOf(tacoLine))), sinImpresoraEnLaDefault, orderNumber = "1234")

        coVerify(exactly = 1) { printerService.printKitchenTicket(any(), impresoraDeLaCaja) }
        assertEquals(1, r.printed)
    }

    @Test
    fun `una estacion que NO va de respaldo nunca cae a la caja`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns null
        every { printerService.getDefaultPrinter(PrinterRole.RECEIPT) } returns impresoraDeLaCaja

        val r = comandaPrinter.printComandas(listOf(plan("st_orphan", listOf(tacoLine))), config, orderNumber = "1234")

        coVerify(exactly = 0) { printerService.printKitchenTicket(any(), any()) }
        assertEquals(listOf("Postres"), r.skippedStations)
    }
}
