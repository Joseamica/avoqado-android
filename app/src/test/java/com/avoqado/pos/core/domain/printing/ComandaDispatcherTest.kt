package com.avoqado.pos.core.domain.printing

import com.avoqado.pos.core.data.lan.ClienteDeComandas
import com.avoqado.pos.core.data.lan.LanPeer
import com.avoqado.pos.core.data.lan.RachaSinAcuse
import com.avoqado.pos.core.data.lan.RespuestaDePantalla
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.kds.data.ComandaTardia
import com.avoqado.pos.kds.data.local.enSuPantalla
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EntregaKds
import com.avoqado.pos.printing.data.EntregaPorWifi
import com.avoqado.pos.printing.data.EntregasEnMemoria
import com.avoqado.pos.printing.data.ReplayDeEntregasKds
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.PantallasAlDia
import com.avoqado.pos.printing.data.PoliticaDeReintento
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReporteDeComandas
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.data.model.KitchenItem
import com.avoqado.pos.printing.data.respaldoQueSobra
import com.avoqado.pos.printing.data.model.KitchenTicketData
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.ProductOverride
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.avoqado.pos.printing.data.AlmacenDeTexto
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.data.model.PrinterRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Before
import org.junit.Test

/**
 * El despachador es la pieza compartida entre el disparo POST-PAGO (mostrador) y el PRE-PAGO
 * (vale de área). Lo que estos tests fijan, en orden de importancia:
 *
 *  1. **NO REGRESIÓN.** Un venue sin vales tiene que producir las mismas llamadas de impresión que
 *     antes de que esta clase existiera: `refresh` sólo si hay venueId, el ticket legado cuando no
 *     hay estaciones, el ruteo cuando sí las hay. Nunca las dos cosas.
 *  2. Sin estaciones NO se deja de imprimir: el default rutea igual (fail-open).
 *  3. El vale de área respeta la tabla de §5.6 y jamás cae al ticket legado del mostrador.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ComandaDispatcherTest {

    private val printConfigRepository = mockk<PrintConfigRepository>(relaxed = true)
    private val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
    private val printerService = mockk<PrinterService>(relaxed = true)

    private lateinit var dispatcher: ComandaDispatcher

    private val taco = RoutableItem(
        orderItemId = "oi_1",
        productId = "prod_1",
        categoryId = "cat_1",
        productName = "Taco",
        quantity = 2,
    )

    /** Venue sin estaciones — lo que devuelve un venue no configurado y también un POS recién
     *  instalado que nunca pudo bajarlas. */
    private val sinEstaciones = PrintConfig()

    private val conEstaciones = PrintConfig(
        stations = listOf(StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_1", active = true)),
        defaultStationId = "st_cocina",
    )

    /** Una estación DESACTIVADA no es una estación: tiene que contar como "sin estaciones". */
    private val soloEstacionInactiva = PrintConfig(
        stations = listOf(StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_1", active = false)),
        defaultStationId = "st_cocina",
    )

    private val ticketLegado = NoStationsFallback.CadaImpresoraDeCocina

    private fun deCocina(id: String, nombre: String = id, copias: Int = 1, automatica: Boolean = true) = SavedPrinter(
        id = id, name = nombre, connectionType = "wifi", address = "192.168.1.50", port = 9100, roles = listOf("kitchen"),
        autoPrintKitchenTickets = automatica, numberOfCopies = copias,
    )

    private fun conImpresoras(vararg impresoras: SavedPrinter) {
        every { printerService.savedPrinters } returns MutableStateFlow(impresoras.toList())
        every { printerService.getPrinters(PrinterRole.KITCHEN) } returns impresoras.toList()
    }

    @Before
    fun setup() {
        coEvery { printConfigRepository.refresh(any()) } returns Unit
        coEvery { printConfigRepository.refreshConTope(any(), any()) } returns Unit
        every { printConfigRepository.getCurrentConfig() } returns sinEstaciones
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        conImpresoras(deCocina("k1", "Cocina"))
        // La config guardada de la caja es la misma que la vigente, salvo donde la prueba diga.
        coEvery { printConfigRepository.savedConfig(any()) } coAnswers { printConfigRepository.getCurrentConfig() }
        coEvery { entrega.entregar(any(), any()) } returns emptySet()
        every { entrega.deviceId } returns "tablet-1"

        // 🔴 NO REGRESIÓN (Task 4): `ComandaDispatcher` ya no llama a `comandaPrinter.printComandas`
        // directo — pasa por `ReintentoDeComanda`, REAL (sin mockear: es justo lo que ya prueba
        // ReintentoDeComandaTest, y mockearlo aquí escondería si el cableado quedó bien), armado
        // con el MISMO mock de `comandaPrinter` de siempre. `ReintentoDeComanda` YA es inyectable
        // por Hilt (Tarea 3 le quitó el parámetro función de su constructor `@Inject`), así que
        // aquí también se construye directo, sin ningún rodeo.
        dispatcher = ComandaDispatcher(
            printConfigRepository,
            ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
            printerService,
        )
    }

    // MARK: - hz:d97109a2:D3 y D7: sin estaciones, todo sale en cada impresora de cocina

    private suspend fun copiasPedidas(omitirSinComanda: Boolean, callarSinCocina: Boolean? = null): Map<String?, Int> {
        val copias = slot<Map<String?, Int>>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), capture(copias), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        dispatcher.dispatch(
            venueId = "venue-1", lines = listOf(taco), orderNumber = "1234", orderType = "En tienda",
            omitirSinComanda = omitirSinComanda, callarSinCocina = callarSinCocina,
        )
        return copias.captured
    }

    @Test
    fun `D7 la venta del POS, el pedido en linea y el reparto se reparten igual, sin pedir una sola hoja`() = runTest {
        assertEquals("venta del POS", emptyMap<String?, Int>(), copiasPedidas(omitirSinComanda = true))
        assertEquals("pedido en línea", emptyMap<String?, Int>(), copiasPedidas(omitirSinComanda = false))
        assertEquals("reparto", emptyMap<String?, Int>(), copiasPedidas(omitirSinComanda = true, callarSinCocina = false))
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        assertEquals("con estaciones, lo de siempre", emptyMap<String?, Int>(), copiasPedidas(omitirSinComanda = false))
    }

    // MARK: - No regresión: el camino POST-PAGO del mostrador

    /** El ticket del mostrador es el de siempre: las impresoras con comandas automáticas, sus copias y un renglón por renglón. */
    @Test
    fun `sin estaciones el mostrador manda el ticket completo a cada impresora de cocina automatica, con sus copias`() = runTest {
        conImpresoras(deCocina("k1", copias = 2), deCocina("k2", automatica = false), deCocina("k3"))
        val planes = slot<List<TicketPlan>>()
        val copias = slot<Map<String?, Int>>()
        coEvery { comandaPrinter.printComandas(capture(planes), any(), any(), any(), any(), any(), capture(copias), any(), any()) } returns
            ComandaPrinter.Result(attempted = 2, printed = 2, skippedNoPrinter = 0, lastError = null)
        val otroTaco = taco.copy(orderItemId = "oi_2")

        dispatcher.dispatch(
            venueId = "venue-1", lines = listOf(taco, otroTaco), orderNumber = "1234", orderType = "En tienda",
            noStationsFallback = ticketLegado,
        )

        assertEquals(listOf("impresora:k1", "impresora:k3"), planes.captured.map { it.stationId })
        assertEquals(mapOf("impresora:k1" to 2, "impresora:k3" to 1), copias.captured)
        assertEquals("sin juntar renglones iguales", listOf("Taco" to 2, "Taco" to 2), planes.captured[0].lines.map { it.productName to it.quantity })
    }

    @Test
    fun `con estaciones activas rutea y no toca el camino legado`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        val plansSlot = slot<List<TicketPlan>>()
        coEvery {
            comandaPrinter.printComandas(capture(plansSlot), conEstaciones, "1234", "En tienda", null)
        } returns ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
            noStationsFallback = ticketLegado,
        )

        coVerify(exactly = 1) { printConfigRepository.refreshConTope("venue-1", any()) }
        coVerify(exactly = 1) { comandaPrinter.printComandas(any(), conEstaciones, "1234", "En tienda", null) }
        assertEquals(listOf("Taco"), plansSlot.captured.single().lines.map { it.productName })
        assertEquals("st_cocina", plansSlot.captured.single().stationId)
    }

    @Test
    fun `una estacion DESACTIVADA cuenta como sin estaciones y cae al ticket legado`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns soloEstacionInactiva

        dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
            noStationsFallback = ticketLegado,
        )

        coVerify(exactly = 1) {
            comandaPrinter.printComandas(match { it.single().stationId == "impresora:k1" }, any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // MARK: - Fail-open: en este dominio el fail-safe NUNCA puede ser no imprimir

    /**
     * Es el default y es deliberado (regla offline-first §4.1a): un local sin estaciones, o un POS
     * recién instalado que nunca pudo bajarlas, tiene que seguir sacando la comanda por su
     * impresora KITCHEN. El motor arma un plan sin estación ("SIN ESTACIÓN") y ComandaPrinter cae a
     * la de cocina. Un guard aquí dejaba a la cocina sin enterarse del pedido.
     */
    @Test
    fun `sin estaciones y sin fallback legado se rutea igual`() = runTest {
        val plansSlot = slot<List<TicketPlan>>()
        coEvery { comandaPrinter.printComandas(capture(plansSlot), any(), any(), any(), any(), copiasPendientes = any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "M-8",
            orderType = "Mesa 8",
        )

        coVerify(exactly = 1) { comandaPrinter.printComandas(any(), sinEstaciones, "M-8", "Mesa 8", null, copiasPendientes = any()) }
        assertNull(plansSlot.captured.single().stationId)
    }

    @Test
    fun `sin venueId no se refresca la config pero SI se imprime`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones

        dispatcher.dispatch(
            venueId = null,
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
            noStationsFallback = ticketLegado,
        )

        coVerify(exactly = 0) { printConfigRepository.refreshConTope(any(), any()) }
        coVerify(exactly = 1) { comandaPrinter.printComandas(any(), conEstaciones, "1234", "En tienda", null) }
    }

    /** Sin renglones no hay nada que mandar a cocina — y ni siquiera se toca la red. */
    @Test
    fun `sin renglones no refresca ni imprime nada`() = runTest {
        dispatcher.dispatch(
            venueId = "venue-1",
            lines = emptyList(),
            orderNumber = "1234",
            orderType = "En tienda",
            noStationsFallback = ticketLegado,
        )

        coVerify(exactly = 0) { printConfigRepository.refreshConTope(any(), any()) }
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
    }

    // MARK: - El resultado del ruteo REGRESA al caller (aviso de comanda que no salió)
    // Testarudo (2026-08-31): la comanda de barra murió en silencio durante días porque el
    // camino automático tiraba el Result. El cobro jamás se frena — pero el cajero se entera.

    @Test
    fun `dispatch devuelve el resultado del ruteo para que el caller pueda avisar`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(
                attempted = 2,
                printed = 1,
                skippedNoPrinter = 1,
                lastError = null,
                skippedStations = listOf("Barra"),
                // Un plan SALTADO nunca entra a `failedPlans` — no hay impresora que reintentar,
                // así que ReintentoDeComanda da esto por definitivo en el primer intento.
            )

        val resultado = dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
        )

        val noSalio = resultado as? EstadoDeComanda.NoSalio
        assertEquals(listOf("Barra"), noSalio?.estaciones)
    }

    /**
     * P1 #10 de la auditoría de Codex (2026-09-07). Esta prueba fijaba el DEFECTO: el camino
     * legado (venue sin estaciones) devolvía `null` siempre, así que un fallo de impresora ahí
     * era indistinguible de un éxito — sin aviso al cajero, sin reintento y sin telemetría.
     * Era exactamente el fallo silencioso que este trabajo existe para matar, conservado en la
     * rama que nadie miró. Ahora el camino legado DA UN VEREDICTO.
     */
    @Test
    fun `P1 el camino legado dice que SALIO cuando ninguna impresora falla`() = runTest {
        conImpresoras(deCocina("k1", "Cocina"))

        val resultado = dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
            noStationsFallback = ticketLegado,
        )

        assertEquals(EstadoDeComanda.Salio, resultado)
    }

    /**
     * P2 #14 de la 2ª auditoría de Codex (2026-09-07). `autoPrintKitchenTicket` devolvía una
     * lista vacía tanto cuando TODAS imprimieron como cuando no había NINGUNA impresora que
     * intentarlo, y el despachador leía lo segundo como éxito.
     *
     * 🔴 Es la mentira más cara de todas: el mostrador cree que la cocina recibió el pedido.
     */
    @Test
    fun `P2 el camino legado NO canta exito cuando no habia ninguna impresora`() = runTest {
        conImpresoras()

        val resultado = dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
            noStationsFallback = ticketLegado,
        )

        val noSalio = resultado as? EstadoDeComanda.NoSalio
        assertEquals(
            "cero intentos se leyó como éxito: el mostrador cree que la cocina recibió el pedido",
            "No hay ninguna impresora de cocina configurada.",
            noSalio?.causa,
        )
    }

    /**
     * D2 (founder, 28-oct): una tienda sin cocina veía «No salió la comanda de: Cocina» después de CADA venta. El veredicto
     * sigue siendo `NoSalio` (cero intentos nunca es éxito: P2 de arriba), pero lleva la marca de que el negocio no tiene
     * ninguna impresora de cocina, para que el mostrador no lo avise.
     */
    @Test
    fun `P2 sin ninguna impresora de cocina el veredicto marca al negocio como sin cocina`() = runTest {
        conImpresoras()

        val resultado = dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
            noStationsFallback = ticketLegado,
        )

        val noSalio = resultado as EstadoDeComanda.NoSalio
        assertTrue("sin impresora de cocina debe venir marcado", noSalio.sinImpresoraDeCocina)
    }

    @Test
    fun `P1 una impresora de cocina que falla NO se marca como negocio sin cocina`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            ComandaPrinter.Result(
                attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "sin papel",
                failedStations = listOf("Cocina"), failedPlans = firstArg(), copiasPendientes = mapOf("impresora:k1" to 1),
            )
        }

        val resultado = dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
            noStationsFallback = ticketLegado,
        )

        val noSalio = resultado as EstadoDeComanda.NoSalio
        assertFalse("una impresora que falla se tiene que seguir avisando", noSalio.sinImpresoraDeCocina)
    }

    @Test
    fun `P1 el camino legado DICE que no salio, con el nombre de la impresora`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            ComandaPrinter.Result(
                attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "sin papel",
                failedStations = listOf("Cocina"), failedPlans = firstArg(), copiasPendientes = mapOf("impresora:k1" to 1),
            )
        }

        val resultado = dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
            noStationsFallback = ticketLegado,
        )

        val noSalio = resultado as? EstadoDeComanda.NoSalio
        assertEquals("un fallo del camino legado volvió a ser mudo", listOf("Cocina"), noSalio?.estaciones)
        assertEquals("1234", noSalio?.orderNumber)
        assertEquals("hz:ffa5d034:D2: ya se puede volver a imprimir", listOf("impresora:k1"), noSalio?.trabajo?.planes?.map { it.stationId })
    }

    // MARK: - maxIntentos se hereda hasta ReintentoDeComanda (ronda de arreglo 1, el KDS)

    /**
     * El KDS pasa `maxIntentos = 1` para no retener la reclamación del pedido mientras otra
     * tablet podría tomarlo. Esta prueba fija que `dispatch` REALMENTE lo hereda hasta
     * `ReintentoDeComanda.insistir` — que un fallo NO dispare ni un solo reintento.
     */
    @Test
    fun `dispatch con maxIntentos 1 no reintenta aunque la impresora siga fallando`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(
                attempted = 1,
                printed = 0,
                skippedNoPrinter = 0,
                lastError = "timeout",
                failedStations = listOf("Cocina"),
                failedPlans = listOf(TicketPlan(stationId = "st_cocina", unrouted = false, lines = emptyList())),
            )

        val resultado = dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
            maxIntentos = 1,
        )

        coVerify(exactly = 1) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
        assertTrue(resultado is EstadoDeComanda.NoSalio)
    }

    /** Sin pasar `maxIntentos`, el default sigue siendo el de siempre — el mostrador no cambia. */
    @Test
    fun `dispatch sin maxIntentos conserva el reintento completo de siempre`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(
                attempted = 1,
                printed = 0,
                skippedNoPrinter = 0,
                lastError = "timeout",
                failedStations = listOf("Cocina"),
                failedPlans = listOf(TicketPlan(stationId = "st_cocina", unrouted = false, lines = emptyList())),
            )

        dispatcher.dispatch(
            venueId = "venue-1",
            lines = listOf(taco),
            orderNumber = "1234",
            orderType = "En tienda",
        )

        coVerify(exactly = PoliticaDeReintento.INTENTOS_MAXIMOS) {
            comandaPrinter.printComandas(any(), any(), any(), any(), any())
        }
    }

    // MARK: - Vale de área (PRE-PAGO) — §5.6

    @Test
    fun `IMMEDIATE dispara la comanda al emitir el vale, con el codigo como numero de orden`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones

        val impreso = dispatcher.dispatchAreaComanda(
            venueId = "venue-1",
            lines = listOf(taco),
            areaTicketCode = "9470000015",
            areaName = "Panadería",
            mode = FulfillmentMode.IMMEDIATE,
            moment = ComandaMoment.AREA_TICKET_ISSUED,
        )

        assertTrue(impreso)
        // El vale (10 dígitos) es el papel que el cliente trae; `ORD-<epoch>` no cabe en 58 mm.
        coVerify(exactly = 1) {
            comandaPrinter.printComandas(any(), conEstaciones, "9470000015", "Panadería", null)
        }
    }

    @Test
    fun `HOLD_UNTIL_PAID imprime al emitir el vale y NO cuando regresa pagado`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones

        val alEmitir = dispatcher.dispatchAreaComanda(
            venueId = "venue-1",
            lines = listOf(taco),
            areaTicketCode = "9470000015",
            areaName = "Cremería",
            mode = FulfillmentMode.HOLD_UNTIL_PAID,
            moment = ComandaMoment.AREA_TICKET_ISSUED,
        )
        val alPagar = dispatcher.dispatchAreaComanda(
            venueId = "venue-1",
            lines = listOf(taco),
            areaTicketCode = "9470000015",
            areaName = "Cremería",
            mode = FulfillmentMode.HOLD_UNTIL_PAID,
            moment = ComandaMoment.AREA_TICKET_PAID,
        )

        assertTrue(alEmitir)
        assertFalse(alPagar)
        coVerify(exactly = 1) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `PREPARE_ON_PAID no imprime al emitir y si al regresar pagado, con el sello PAGADO`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones

        val alEmitir = dispatcher.dispatchAreaComanda(
            venueId = "venue-1",
            lines = listOf(taco),
            areaTicketCode = "9470000015",
            areaName = "Cafetería",
            mode = FulfillmentMode.PREPARE_ON_PAID,
            moment = ComandaMoment.AREA_TICKET_ISSUED,
        )
        assertFalse(alEmitir)
        // Un modo que no toca no debe ni refrescar la config: cero efectos.
        coVerify(exactly = 0) { printConfigRepository.refreshConTope(any(), any()) }
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }

        val alPagar = dispatcher.dispatchAreaComanda(
            venueId = "venue-1",
            lines = listOf(taco),
            areaTicketCode = "9470000015",
            areaName = "Cafetería",
            mode = FulfillmentMode.PREPARE_ON_PAID,
            moment = ComandaMoment.AREA_TICKET_PAID,
        )
        assertTrue(alPagar)
        coVerify(exactly = 1) {
            comandaPrinter.printComandas(any(), conEstaciones, "9470000015", "Cafetería · PAGADO", null)
        }
    }

    /** El vale NUNCA cae al ticket legado del mostrador: rutea siempre (fail-open). */
    @Test
    fun `el vale rutea aunque el venue no tenga estaciones`() = runTest {
        val impreso = dispatcher.dispatchAreaComanda(
            venueId = "venue-1",
            lines = listOf(taco),
            areaTicketCode = "9470000015",
            areaName = null,
            mode = FulfillmentMode.IMMEDIATE,
            moment = ComandaMoment.AREA_TICKET_ISSUED,
        )

        assertTrue(impreso)
        coVerify(exactly = 1) {
            comandaPrinter.printComandas(any(), sinEstaciones, "9470000015", "Vale de área", null, copiasPendientes = any())
        }
    }

    // MARK: - Etapa 3 del KDS (3.4): la caja decide por estación

    private val cola = mockk<SyncOutbox>(relaxed = true)
    private val entrega = mockk<EntregaPorWifi>(relaxed = true)
    private val barraSoloPantalla = StationInfo(id = "st_barra", name = "Barra", printerId = null, active = true, hasKitchenDisplay = true)
    private val conBarraSoloPantalla = PrintConfig(
        stations = listOf(StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_1", active = true), barraSoloPantalla),
        productOverrides = listOf(ProductOverride(productId = "prod_cafe", printStationId = "st_barra")),
        defaultStationId = "st_cocina",
    )
    private val cafe = RoutableItem(orderItemId = "oi_2", productId = "prod_cafe", categoryId = null, productName = "Café", quantity = 1)

    private fun despachadorConCola() = ComandaDispatcher(
        printConfigRepository,
        ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
        printerService,
        cola,
        entrega,
    )

    /** La impresora imprime TODO; anota qué planes y con qué config (la de la hoja de respaldo). */
    private fun imprimeTodo(planes: MutableList<List<TicketPlan>>, configs: MutableList<PrintConfig>) {
        coEvery { comandaPrinter.printComandas(capture(planes), capture(configs), any(), any(), any()) } answers {
            val p = firstArg<List<TicketPlan>>()
            ComandaPrinter.Result(attempted = p.size, printed = p.size, skippedNoPrinter = 0, lastError = null)
        }
    }

    @Test
    fun `P1 con acuse de la pantalla la estacion solo pantalla NO se imprime ni se marca`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val planes = mutableListOf<List<TicketPlan>>()
        val configs = mutableListOf<PrintConfig>()
        imprimeTodo(planes, configs)
        coEvery { entrega.entregar(any(), any()) } returns setOf("st_barra")

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(taco, cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        )

        assertEquals(listOf("st_cocina"), planes.single().map { it.stationId })
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 sin acuse la estacion solo pantalla sale de RESPALDO aunque el servidor tenga la venta, y se marca con el folio del servidor`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val planes = mutableListOf<List<TicketPlan>>()
        val configs = mutableListOf<PrintConfig>()
        imprimeTodo(planes, configs)
        val marca = slot<JsonObject>()
        coEvery { cola.enqueue("venue-1", "KDS_TICKET_MARK", capture(marca), any(), false) } returns "m-1"

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(taco, cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        )

        assertEquals(listOf("st_cocina", "st_barra"), planes.flatten().map { it.stationId })
        assertEquals(listOf(false, true), configs.distinct().single().stations.map { it.respaldoLocal })
        assertEquals("sale:ext-1:st_barra", marca.captured["sourceKey"]!!.jsonPrimitive.content)
        assertEquals("st_barra", marca.captured["stationId"]!!.jsonPrimitive.content)
        assertEquals("FALLBACK_PRINTED", marca.captured["action"]!!.jsonPrimitive.content)
        assertEquals("1234", marca.captured["label"]!!.jsonPrimitive.content)
        coVerify(exactly = 1) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    /**
     * I-1 de la revisión (ronda 1): hoy esto se sostiene sólo porque `ReintentoDeComanda.insistir` mete las
     * `saltadas` dentro de `NoSalio.estaciones` (`ReintentoDeComanda.kt:177`). Sin esta prueba, una regresión
     * que leyera sólo `failedStations` marcaría papel que nunca existió y la pantalla escondería una comanda
     * que nadie vio.
     */
    @Test
    fun `P1 sin ninguna impresora a la mano el respaldo se salta y no se marca`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        // Como `ComandaPrinter`: lo saltado va por nombre Y por plan.
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } answers {
            ComandaPrinter.Result(
                attempted = 1, printed = 0, skippedNoPrinter = 1, lastError = null,
                skippedStations = listOf("Barra"), skippedPlans = firstArg(), failedPlans = emptyList(),
            )
        }

        val estado = despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = false, origenDelFolio = "sale:ext-1",
        )

        assertTrue(estado is EstadoDeComanda.NoSalio)
        assertEquals(listOf("Barra"), (estado as EstadoDeComanda.NoSalio).estaciones)
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    /** I-1 de la revisión: dos estaciones de respaldo, una sale y la otra truena — sólo la que salió se marca. */
    @Test
    fun `P1 dos respaldos - Barra sale y Postres truena - solo Barra se marca`() = runTest {
        val postresSoloPantalla = StationInfo(id = "st_postres", name = "Postres", printerId = null, active = true, hasKitchenDisplay = true)
        val conDosRespaldos = conBarraSoloPantalla.copy(
            stations = conBarraSoloPantalla.stations + postresSoloPantalla,
            productOverrides = conBarraSoloPantalla.productOverrides + ProductOverride(productId = "prod_postre", printStationId = "st_postres"),
        )
        every { printConfigRepository.getCurrentConfig() } returns conDosRespaldos
        val postre = RoutableItem(orderItemId = "oi_3", productId = "prod_postre", categoryId = null, productName = "Pastel", quantity = 1)
        val planPostres = TicketPlan("st_postres", false, listOf(ConsolidatedLine("Pastel", 1, emptyList(), null, listOf("oi_3"))))
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns ComandaPrinter.Result(
            attempted = 2, printed = 1, skippedNoPrinter = 0, lastError = "offline",
            failedStations = listOf("Postres"), failedPlans = listOf(planPostres),
        )
        val marcas = mutableListOf<JsonObject>()
        coEvery { cola.enqueue(any(), any(), any(), any(), any()) } answers {
            marcas += thirdArg<JsonObject>()
            "m-x"
        }

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(cafe, postre), orderNumber = "1234", orderType = "En tienda",
            maxIntentos = 1, servidorLaTiene = false, origenDelFolio = "sale:ext-1",
        )

        assertEquals(1, marcas.size)
        assertEquals("sale:ext-1:st_barra", marcas.single()["sourceKey"]!!.jsonPrimitive.content)
    }

    @Test
    fun `P1 si el papel de respaldo NO salio no se marca - la pantalla lo mostrara al volver la red`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val planBarra = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns ComandaPrinter.Result(
            attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "offline",
            failedStations = listOf("Barra"), failedPlans = listOf(planBarra),
        )

        val estado = despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            maxIntentos = 1, servidorLaTiene = false, origenDelFolio = "sale:ext-1",
        )

        assertTrue(estado is EstadoDeComanda.NoSalio)
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sin folio el respaldo se imprime igual pero no se marca`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val planes = mutableListOf<List<TicketPlan>>()
        val configs = mutableListOf<PrintConfig>()
        imprimeTodo(planes, configs)

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = false, origenDelFolio = null,
        )

        assertEquals(listOf("st_barra"), planes.single().map { it.stationId })
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sin decision del llamador (null) la estacion solo pantalla se imprime como antes`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val planes = mutableListOf<List<TicketPlan>>()
        val configs = mutableListOf<PrintConfig>()
        imprimeTodo(planes, configs)

        despachadorConCola().dispatch(venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "Delivery")

        assertEquals(listOf("st_barra"), planes.single().map { it.stationId })
        assertEquals(listOf(false, false), configs.single().stations.map { it.respaldoLocal })
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 un venue SIN pantallas no cambia nada ni toca la cola aunque vaya sin red`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        val planes = mutableListOf<List<TicketPlan>>()
        val configs = mutableListOf<PrintConfig>()
        imprimeTodo(planes, configs)

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(taco), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = false, origenDelFolio = "sale:ext-1",
        )

        assertEquals(conEstaciones, configs.single())
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `si TODO va a pantallas que acusaron no imprime ni reporta`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        coEvery { entrega.entregar(any(), any()) } returns setOf("st_barra")

        val estado = despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        )

        assertNull(estado)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
    }

    /**
     * M-4 de la revisión (ronda 1): en producción `trabajo` sobrevive a un reinicio de la app dentro de
     * `ComandasPendientesStore`, que lo pasa por JSON. `respaldoLocal` no es `@Transient` y `true` no es su
     * default, así que el round-trip debería conservarlo — pero nada lo fijaba. Aquí se serializa y
     * deserializa ANTES de reintentar, igual que el store real.
     */
    @Test
    fun `P1 volver a imprimir un respaldo conserva la marca de respaldo con la config vigente`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val planes = mutableListOf<List<TicketPlan>>()
        val configs = mutableListOf<PrintConfig>()
        imprimeTodo(planes, configs)
        val trabajoOriginal = TrabajoPendiente(
            planes = listOf(TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))),
            config = KitchenDeliveryPolicy.conRespaldo(conBarraSoloPantalla, listOf("st_barra")),
            orderNumber = "1234",
            orderType = "En tienda",
            serverName = null,
            comboNames = emptyMap(),
            venueId = "venue-1",
            orderId = null,
        )
        val json = Json { ignoreUnknownKeys = true }
        val trabajo = json.decodeFromString(
            TrabajoPendiente.serializer(),
            json.encodeToString(TrabajoPendiente.serializer(), trabajoOriginal),
        )
        assertTrue("el round-trip de JSON tiene que conservar la marca de respaldo", trabajo.config.stations.single { it.id == "st_barra" }.respaldoLocal)

        despachadorConCola().reintentar(trabajo)

        assertEquals(listOf(false, true), configs.single().stations.map { it.respaldoLocal })
    }

    /**
     * El despacho de una RONDA corre en el ámbito del despachador (vive con la app), no en el de la pantalla que lo
     * pidió: `despacharEnFondo` regresa al instante y el estado final llega después, por su callback. Que cerrar la
     * pantalla de la mesa no lo cancela lo prueba `TableOrderRondaConLlaveTest` (Task 9).
     */
    @Test
    fun `despacharEnFondo corre el mismo despacho por pedido y en orden, y entrega cada estado por su callback`() {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        val estados = java.util.concurrent.CopyOnWriteArrayList<EstadoDeComanda>()
        val encabezados = java.util.concurrent.CopyOnWriteArrayList<String>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } answers {
            encabezados += arg<String>(3)
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        }

        dispatcher.despacharEnFondo(
            venueId = "venue-1",
            orderNumber = "1234",
            pedidos = listOf(
                ComandaDispatcher.Pedido(listOf(taco), "Mesa 5 · Aperitivos"),
                ComandaDispatcher.Pedido(listOf(taco), "Mesa 5 · Principales"),
            ),
            alCambiarEstado = { estados += it },
        )

        runBlocking { withTimeout(5_000) { while (estados.size < 2) delay(10) } }
        assertEquals(listOf(EstadoDeComanda.Salio, EstadoDeComanda.Salio), estados.toList())
        assertEquals(listOf("Mesa 5 · Aperitivos", "Mesa 5 · Principales"), encabezados.toList())
        // Codex 3.6 (#4): UNA config para toda la ronda — se refresca una vez, no una por tiempo.
        coVerify(exactly = 1) { printConfigRepository.refreshConTope("venue-1", any()) }
    }

    /**
     * I-2 de la revisión (ronda 1): sin guarda por pedido, un `dispatch` que revienta se saltaba TODO lo que
     * seguía en el `for` — el mesero de "Mesa 5 · Principales" nunca se enteraba, y el único rastro quedaba en
     * el log del `CoroutineExceptionHandler`. `dispatch` está documentado como que no lanza, pero
     * `internalPrinterForRouting()` (bind AIDL, fuera del try/catch por plan) y el `alCambiarEstado` del
     * llamador sí pueden.
     */
    @Test
    fun `despacharEnFondo no deja que un pedido que truena se lleve entre pies a los que siguen`() {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        val estados = java.util.concurrent.CopyOnWriteArrayList<EstadoDeComanda>()
        var llamada = 0
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } answers {
            llamada++
            if (llamada == 1) throw RuntimeException("AIDL no conectó")
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        }

        dispatcher.despacharEnFondo(
            venueId = "venue-1",
            orderNumber = "1234",
            pedidos = listOf(
                ComandaDispatcher.Pedido(listOf(taco), "Mesa 5 · Aperitivos"),
                ComandaDispatcher.Pedido(listOf(taco), "Mesa 5 · Principales"),
            ),
            alCambiarEstado = { estados += it },
        )

        runBlocking { withTimeout(5_000) { while (estados.size < 2) delay(10) } }
        assertTrue("el primer pedido tiene que avisar NoSalio, no desaparecer", estados[0] is EstadoDeComanda.NoSalio)
        assertEquals(listOf("Mesa 5 · Aperitivos"), (estados[0] as EstadoDeComanda.NoSalio).estaciones)
        assertEquals("el segundo pedido tiene que seguir imprimiendo", EstadoDeComanda.Salio, estados[1])
    }

    @Test
    fun `KDS 3_6 la ronda manda a la pantalla la mesa y el tiempo, y el papel de respaldo conserva su encabezado`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        imprimeTodo(mutableListOf(), mutableListOf())
        val entregas = slot<List<EntregaKds>>()
        coEvery { entrega.entregar(capture(entregas), any()) } returns emptySet()

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(taco, cafe), orderNumber = "1234", orderType = "Mesa 8 \u00b7 Aperitivos",
            servidorLaTiene = true, origenDelFolio = "round:rk-1", orderId = "ord-1",
            etiquetaPantalla = "Mesa 8", curso = "Aperitivos",
        )

        val e = entregas.captured.single()
        assertEquals("Mesa 8", e.mensaje.orderType)
        assertEquals(listOf("Aperitivos"), e.mensaje.items.map { it.course })
        assertEquals("Mesa 8 \u00b7 Aperitivos", e.trabajoDeRespaldo!!.orderType)
    }

    @Test
    fun `P1 la entrega se guarda antes de empujar y se cierra despues del papel`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val planes = mutableListOf<List<TicketPlan>>()
        val configs = mutableListOf<PrintConfig>()
        imprimeTodo(planes, configs)
        val entregas = slot<List<EntregaKds>>()
        coEvery { entrega.entregar(capture(entregas), any()) } returns emptySet()

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(taco, cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1", orderId = "ord-1",
        )

        // Sólo Barra (sólo pantalla) se empuja: Cocina no tiene pantalla. Y la entrega lleva su trabajo de respaldo congelado.
        val e = entregas.captured.single()
        assertEquals("sale:ext-1:st_barra", e.mensaje.sourceKey)
        assertEquals("tablet-1", e.mensaje.deviceId)
        assertEquals("ord-1", e.mensaje.orderId)
        assertEquals(listOf("Café"), e.mensaje.items.map { it.productName })
        assertEquals(listOf(false, true), e.trabajoDeRespaldo!!.config.stations.map { it.respaldoLocal })
        coVerifyOrder {
            entrega.entregar(any(), any())
            comandaPrinter.printComandas(any(), any(), any(), any(), any())
            entrega.cerrar(any())
        }
    }

    @Test
    fun `impresora mas pantalla se empuja SIN trabajo de respaldo y su papel sale como hoy`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig(
            stations = listOf(StationInfo(id = "st_barra", name = "Barra", printerId = "pr_2", active = true, hasKitchenDisplay = true)),
            productOverrides = listOf(ProductOverride(productId = "prod_cafe", printStationId = "st_barra")),
            defaultStationId = "st_barra",
        )
        val planes = mutableListOf<List<TicketPlan>>()
        val configs = mutableListOf<PrintConfig>()
        imprimeTodo(planes, configs)
        val entregas = slot<List<EntregaKds>>()
        coEvery { entrega.entregar(capture(entregas), any()) } returns setOf("st_barra")

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        )

        assertNull(entregas.captured.single().trabajoDeRespaldo)
        assertEquals(listOf("st_barra"), planes.single().map { it.stationId })
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sin folio o sin decision del llamador no se empuja nada`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        imprimeTodo(mutableListOf(), mutableListOf())

        despachadorConCola().dispatch(venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda", servidorLaTiene = true, origenDelFolio = null)
        despachadorConCola().dispatch(venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "Delivery")

        coVerify(exactly = 0) { entrega.entregar(any(), any()) }
    }

    // MARK: - Etapa 3 del KDS (3.5), ronda 1 de la revisión: cuándo se borra la fila de la entrega (I2)

    @Test
    fun `P1 si insistir truena las filas de la entrega NO se borran - el replay las retoma`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } throws RuntimeException("AIDL no conectó")

        val resultado = runCatching {
            despachadorConCola().dispatch(
                venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
                servidorLaTiene = true, origenDelFolio = "sale:ext-1",
            )
        }

        assertTrue(resultado.isFailure)
        coVerify(exactly = 1) { entrega.entregar(any(), any()) }
        coVerify(exactly = 0) { entrega.cerrar(any()) }
        // N2 (ronda 2): se SUELTA para que el reloj del replay la retome en este mismo proceso, sin esperar a reabrir.
        coVerify(exactly = 1) { entrega.soltar(match { l -> l.map { it.mensaje.sourceKey } == listOf("sale:ext-1:st_barra") }, any()) }
    }

    @Test
    fun `P1 la fila del respaldo que TRONO se queda y la del respaldo que SI salio se borra`() = runTest {
        val postresSoloPantalla = StationInfo(id = "st_postres", name = "Postres", printerId = null, active = true, hasKitchenDisplay = true)
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla.copy(
            stations = conBarraSoloPantalla.stations + postresSoloPantalla,
            productOverrides = conBarraSoloPantalla.productOverrides + ProductOverride(productId = "prod_postre", printStationId = "st_postres"),
        )
        val postre = RoutableItem(orderItemId = "oi_3", productId = "prod_postre", categoryId = null, productName = "Pastel", quantity = 1)
        // Barra sale, Postres truena: el plan que truena es EL MISMO que se mandó (ComandaPrinter devuelve sus instancias).
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } answers {
            val postres = firstArg<List<TicketPlan>>().filter { it.stationId == "st_postres" }
            ComandaPrinter.Result(
                attempted = 2, printed = 1, skippedNoPrinter = 0, lastError = "offline",
                failedStations = listOf("Postres"), failedPlans = postres,
            )
        }
        val cerradas = slot<List<EntregaKds>>()
        coEvery { entrega.cerrar(capture(cerradas)) } returns Unit

        val estado = despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(cafe, postre), orderNumber = "1234", orderType = "En tienda",
            maxIntentos = 1, servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        )

        assertTrue(estado is EstadoDeComanda.NoSalio)
        assertEquals(listOf("sale:ext-1:st_barra"), cerradas.captured.map { it.mensaje.sourceKey })
        // N2 (ronda 2): la que tronó se queda Y se suelta — el reloj del replay la retoma sin reabrir la app.
        coVerify(exactly = 1) { entrega.soltar(match { l -> l.map { it.mensaje.sourceKey } == listOf("sale:ext-1:st_postres") }, any()) }
    }

    /** Sin impresora no hay papel que reintentar (reenviarla no le inventa una); su copia se queda para su pantalla (hz:74e85c6b:D2). */
    @Test
    fun `P1 una estacion solo pantalla sin ninguna impresora a la mano deja su fila sin papel, para su pantalla`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        // Como `ComandaPrinter`: lo saltado va por nombre Y por plan.
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } answers {
            ComandaPrinter.Result(
                attempted = 1, printed = 0, skippedNoPrinter = 1, lastError = null,
                skippedStations = listOf("Barra"), skippedPlans = firstArg(), failedPlans = emptyList(),
            )
        }

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        )

        coVerify(exactly = 1) { entrega.quitarPapel("venue-1", "1234", match { p -> p.map { it.stationId } == listOf("st_barra") }) }
        coVerify(exactly = 0) { entrega.cerrar(any()) }
    }

    /** Ninguna impresora a la mano: TODOS los planes se saltan (con su plan, como `ComandaPrinter`), con estos nombres. */
    private fun sinNingunaImpresora() {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } answers {
            val p = firstArg<List<TicketPlan>>()
            val config = secondArg<PrintConfig>()
            ComandaPrinter.Result(
                attempted = p.size, printed = 0, skippedNoPrinter = p.size, lastError = null,
                skippedStations = p.map { plan -> config.stations.firstOrNull { it.id == plan.stationId }?.name ?: "SIN ESTACIÓN" },
                failedPlans = emptyList(), skippedPlans = p,
            )
        }
    }

    /** D6 de Flautas: lo que el SERVIDOR dijo en su último sondeo sobre qué estaciones tienen pantalla de cocina. */
    private fun despachadorConPantallas(vararg pantallasDelServidor: String): ComandaDispatcher {
        val estado = mockk<com.avoqado.pos.kds.data.EstadoDePantallasDeCocina>()
        every { estado.esPantallaDelServidor(any()) } answers { firstArg<String>() in pantallasDelServidor }
        return ComandaDispatcher(
            printConfigRepository,
            ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
            printerService,
            cola,
            entrega,
            estado,
        )
    }

    /**
     * Flautas (20-nov, hz:0555ee15:D6, opción B «como Square y Toast»): Barra «sólo pantalla», sin impresora a la mano, y su
     * pantalla no acusa por el WiFi. La venta ya está en el servidor, que le arma su comanda a la pantalla, y el servidor
     * sigue teniendo a Barra como pantalla: sale marcada `pantallaLaRecibe` y no se avisa en cada orden (si la pantalla no
     * está conectada, lo dice la franja fija).
     */
    @Test
    fun `D6 en linea la sola pantalla sin acuse y sin ninguna impresora sale marcada`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        sinNingunaImpresora()

        val estado = despachadorConPantallas("st_barra").dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        ) as EstadoDeComanda.NoSalio

        assertTrue(estado.pantallaLaRecibe)
        assertFalse("no es la marca D2 de negocio sin cocina", estado.sinImpresoraDeCocina)
    }

    /**
     * Codex r8 #3 (y r1 #2, r2 #2): el dueño apagó la pantalla de Barra en el panel y la caja sigue con su copia vieja de la
     * config. El servidor ya no la tiene como pantalla: nadie va a ver esa comanda, así que se avisa.
     */
    @Test
    fun `D6 si el servidor ya no tiene a la estacion como pantalla NO sale marcada`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        sinNingunaImpresora()

        val estado = despachadorConPantallas(/* ninguna */).dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        ) as EstadoDeComanda.NoSalio

        assertFalse(estado.pantallaLaRecibe)
    }

    /** D6: sin lo que dice el servidor (pruebas viejas, armado a mano) nunca se calla. */
    @Test
    fun `D6 sin el estado de las pantallas del servidor NO sale marcada`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        sinNingunaImpresora()

        val estado = despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        ) as EstadoDeComanda.NoSalio

        assertFalse(estado.pantallaLaRecibe)
    }

    /** D6: sin red el servidor no la tiene y la pantalla no la puede tomar: se avisa. */
    @Test
    fun `D6 sin red NO sale marcada`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        sinNingunaImpresora()

        val estado = despachadorConPantallas("st_barra").dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = false, origenDelFolio = "sale:ext-1",
        ) as EstadoDeComanda.NoSalio

        assertFalse(estado.pantallaLaRecibe)
    }

    /** D6: si también se quedó sin papel una estación que NO es de pantalla (Cocina), nadie más la tiene: se avisa. */
    @Test
    fun `D6 si tambien se salto una estacion que no es de pantalla NO sale marcada`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        sinNingunaImpresora()

        val estado = despachadorConPantallas("st_barra", "st_cocina").dispatch(
            venueId = "venue-1", lines = listOf(taco, cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        ) as EstadoDeComanda.NoSalio

        assertFalse(estado.pantallaLaRecibe)
    }

    /**
     * Codex r1 #3: una estación REAL «sólo pantalla» llamada «SIN ESTACIÓN» y otro producto sin ruta ni default. Los dos se
     * saltan con el MISMO nombre; se decide por id: lo sin ruta no tiene, así que no se calla.
     */
    @Test
    fun `D6 una estacion llamada SIN ESTACION no esconde lo que se quedo sin ruta`() = runTest {
        val sinEstacionDePantalla = StationInfo(id = "st_x", name = "SIN ESTACIÓN", printerId = null, active = true, hasKitchenDisplay = true)
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig(
            stations = listOf(sinEstacionDePantalla),
            productOverrides = listOf(ProductOverride(productId = "prod_cafe", printStationId = "st_x")),
            defaultStationId = null,
        )
        sinNingunaImpresora()

        val estado = despachadorConPantallas("st_x").dispatch(
            venueId = "venue-1", lines = listOf(taco, cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        ) as EstadoDeComanda.NoSalio

        assertFalse(estado.pantallaLaRecibe)
    }

    /** D6: con una impresora que TRONÓ el negocio sí espera papel: se avisa y queda para «Volver a imprimir». */
    @Test
    fun `D6 un respaldo cuya impresora trono NO sale marcado`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } answers {
            val p = firstArg<List<TicketPlan>>()
            ComandaPrinter.Result(attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "timeout", failedPlans = p, failedStations = listOf("Barra"))
        }

        val estado = despachadorConPantallas("st_barra").dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1", maxIntentos = 1,
        ) as EstadoDeComanda.NoSalio

        assertFalse(estado.pantallaLaRecibe)
    }

    /** M9 (a): la promesa de la 3.5 — sin internet, la pantalla acusa por el WiFi del local y no sale papel. */
    @Test
    fun `P1 sin red pero con acuse la estacion solo pantalla no se imprime ni se marca`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())
        coEvery { entrega.entregar(any(), any()) } returns setOf("st_barra")

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(taco, cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = false, origenDelFolio = "sale:ext-1",
        )

        assertEquals(listOf("st_cocina"), planes.single().map { it.stationId })
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    /**
     * M5 (declarado): en línea y SIN folio no hay nada que empujar ni acuse posible. En la 3.4 la «sólo pantalla» no se
     * imprimía (el servidor alimenta su pantalla); desde la 3.5 el acuse decide, así que sale en papel de respaldo SIN
     * marca y la pantalla también la mostrará: duplicado, nunca pérdida.
     */
    @Test
    fun `en linea y sin folio la estacion solo pantalla sale en papel sin marca`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())

        despachadorConCola().dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = null,
        )

        assertEquals(listOf("st_barra"), planes.single().map { it.stationId })
        coVerify(exactly = 0) { entrega.entregar(any(), any()) }
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    /** El papel de respaldo que por fin sale («Volver a imprimir» o el reloj de la libreta) cierra su fila pendiente. */
    @Test
    fun `P1 volver a imprimir cierra la fila del respaldo que por fin salio, y un trabajo sin respaldo no toca nada`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        imprimeTodo(mutableListOf(), mutableListOf())
        val planBarra = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))
        val planCocina = TicketPlan("st_cocina", false, listOf(ConsolidatedLine("Taco", 2, emptyList(), null, listOf("oi_1"))))
        val trabajo = TrabajoPendiente(
            planes = listOf(planCocina, planBarra),
            config = KitchenDeliveryPolicy.conRespaldo(conBarraSoloPantalla, listOf("st_barra")),
            orderNumber = "1234", orderType = "En tienda", serverName = null, comboNames = emptyMap(),
            venueId = "venue-1", orderId = null,
        )

        despachadorConCola().reintentar(trabajo)
        despachadorConCola().reintentar(trabajo.copy(config = conBarraSoloPantalla))

        coVerify(exactly = 1) { entrega.cerrarPorPapel("venue-1", "1234", listOf(planBarra)) }
        coVerify(exactly = 1) { entrega.cerrarPorPapel(any(), any(), any()) }
    }

    /**
     * Ronda 3 (la duda 2 de la ronda 2): un despacho CANCELADO a media impresión (se cayó su ámbito) también SUELTA sus
     * filas — bajo `NonCancellable` — para que el reloj del replay las retome en este mismo proceso.
     */
    @Test
    fun `P1 si el despacho se cancela a media impresion sus filas se sueltan`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        // m2 de la re-revisión 2: el `soltar` real escribe en Room, que en un contexto CANCELADO lanza. El mock hace lo
        // mismo (`ensureActive`) y sólo cuenta el soltar que TERMINÓ: sin `NonCancellable` esto se queda en 0.
        var soltadasDeVerdad = 0
        coEvery { entrega.soltar(any(), any()) } coAnswers {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            soltadasDeVerdad++
        }

        val despacho = launch {
            despachadorConCola().dispatch(
                venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
                servidorLaTiene = true, origenDelFolio = "sale:ext-1",
            )
        }
        runCurrent()
        despacho.cancelAndJoin()

        coVerify(exactly = 0) { entrega.cerrar(any()) }
        coVerify(exactly = 1) { entrega.soltar(match { l -> l.map { it.mensaje.sourceKey } == listOf("sale:ext-1:st_barra") }, any()) }
        assertEquals("el soltar tiene que TERMINAR aunque el despacho esté cancelado", 1, soltadasDeVerdad)
    }

    // MARK: - Revisión final de la rama (3.5): I1 e I3, con la EntregaPorWifi REAL sobre una tabla en memoria

    private val pantallaBarra = LanPeer("cpad", "10.0.0.5", 9000, kdsStations = setOf("st_barra"))
    private val transporteLan = mockk<TransporteLan> {
        every { deviceId } returns "tablet-1"
        every { racha } returns RachaSinAcuse()
        every { pantallasDe("st_barra") } returns listOf(pantallaBarra)
    }

    private fun despachadorConWifi(wifi: EntregaPorWifi) = ComandaDispatcher(
        printConfigRepository,
        ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
        printerService,
        cola,
        wifi,
    )

    /** hz:74e85c6b:D2: quien le ofrece a las pantallas lo que no recibieron, sobre la misma [tabla]. */
    private fun pantallasAlDia(tabla: EntregasEnMemoria, cliente: ClienteDeComandas, sesion: SecureStorage): PantallasAlDia {
        coEvery { cola.sigueEnPie(any(), any()) } returns true
        return PantallasAlDia(tabla, transporteLan, cliente,
            mockk { coEvery { paraPantalla(any()) } answers { ComandaTardia(firstArg()) } }, mockk(relaxed = true), cola, sesion)
    }

    /**
     * I1: el empuje vivía FUERA del `try` que protege a `insistir`. Cancelar el despacho mientras empuja (el cajero sale
     * de la pantalla de cobro) dejaba la fila «en curso» (`soltadaEnMillis` nulo): el replay la saltaba en cada tic y a
     * las 8 h la tiraba sin papel. Ahora se SUELTA —bajo `NonCancellable`— y el reloj la retoma.
     */
    @Test
    fun `P1 cancelar el despacho durante el empuje suelta las filas guardadas y el reloj las retoma`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val tabla = EntregasEnMemoria()
        val cliente = mockk<ClienteDeComandas> { coEvery { entregar(pantallaBarra, any(), any()) } coAnswers { awaitCancellation() } }
        val wifi = EntregaPorWifi(transporteLan, tabla, cliente)
        val despachador = despachadorConWifi(wifi)

        val despacho = launch {
            despachador.dispatch(
                venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda",
                servidorLaTiene = false, origenDelFolio = "sale:ext-1",
            )
        }
        runCurrent()
        assertNull("empujando: la fila es de un despacho en curso", tabla.filas.values.single().soltadaEnMillis)
        despacho.cancelAndJoin()

        val fila = tabla.filas.values.single()
        assertNotNull("cancelado a media entrega: la fila se SUELTA para que el replay la retome", fila.soltadaEnMillis)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }

        // El reloj la toma en este mismo proceso (no la salta como «despacho en curso») y la pantalla acusa: ya no hace falta su hoja.
        coEvery { cliente.ofrecer(pantallaBarra, any(), any()) } returns RespuestaDePantalla.ACUSE
        val sesion = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" }
        pantallasAlDia(tabla, cliente, sesion).pasada("venue-1", arranqueDelProceso = 0L, ahora = fila.creadaEnMillis + 1_000)

        assertTrue("la pantalla ya la tiene", tabla.filas.values.single().enSuPantalla)
    }

    /**
     * I3: los cursos de una ronda comparten folio y se despachan uno tras otro. Si el proceso moría entre el acuse del
     * curso 1 y el despacho del curso 2, el curso 2 no tenía fila (ni WiFi ni papel al reabrir), y un LISTO sin red sobre
     * el curso 1 cerraba el folio entero en el servidor. Ahora TODOS los cursos quedan en disco antes del primer empuje.
     */
    @Test
    fun `P1 con dos cursos la fila del segundo queda en disco antes de que el primero toque la red`() {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        imprimeTodo(mutableListOf(), mutableListOf())
        val tabla = EntregasEnMemoria()
        val empujando = CompletableDeferred<Unit>()
        val puerta = CompletableDeferred<Boolean>()
        val cliente = mockk<ClienteDeComandas> {
            coEvery { entregar(pantallaBarra, any(), any()) } coAnswers { empujando.complete(Unit); puerta.await() }
        }
        val limonada = RoutableItem(orderItemId = "oi_4", productId = "prod_cafe", categoryId = null, productName = "Limonada", quantity = 1)

        despachadorConWifi(EntregaPorWifi(transporteLan, tabla, cliente)).despacharEnFondo(
            venueId = "venue-1",
            orderNumber = "1234",
            pedidos = listOf(
                ComandaDispatcher.Pedido(listOf(cafe), "Mesa 5 · Aperitivos"),
                ComandaDispatcher.Pedido(listOf(limonada), "Mesa 5 · Principales"),
            ),
            servidorLaTiene = false,
            origenDelFolio = "round:rk",
        )
        try {
            runBlocking { withTimeout(5_000) { empujando.await() } }
            assertEquals(
                "mientras el curso 1 empuja, el curso 2 ya está en disco",
                setOf("round:rk:st_barra|oi_2", "round:rk:st_barra|oi_4"),
                tabla.filas.keys.toSet(),
            )
        } finally {
            puerta.complete(false)
        }

        // Sin acuse, los dos cursos salen en papel de respaldo y ninguna fila se queda atrás.
        runBlocking { withTimeout(5_000) { while (tabla.filas.isNotEmpty()) delay(10) } }
    }

    // MARK: - Codex 3.6 (#1): el papel de UN tiempo no puede esconder la ronda entera

    private val limonada = RoutableItem(orderItemId = "oi_4", productId = "prod_cafe", categoryId = null, productName = "Limonada", quantity = 1)

    /**
     * Los tiempos de una ronda comparten folio (`round:<llave>:<estación>`) y el servidor esconde el folio ENTERO con la
     * marca. El tiempo 1 llegó a la pantalla (sin papel); el tiempo 2 salió en papel de respaldo. Si su marca escondiera el
     * folio, el tiempo 1 desaparecería de la pantalla sin haber salido nunca en papel: pérdida. Sin marca, el tiempo 2 se ve
     * en papel Y en la pantalla (duplicado, nunca pérdida).
     */
    @Test
    fun `P1 una ronda de dos tiempos con acuse solo en el primero saca el segundo en papel SIN marcar el folio de la ronda`() {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())
        val cliente = mockk<ClienteDeComandas> {
            coEvery { entregar(pantallaBarra, match { m -> m.items.any { it.id == "oi_2" } }, any()) } returns true
            coEvery { entregar(pantallaBarra, match { m -> m.items.any { it.id == "oi_4" } }, any()) } returns false
        }

        val ronda = despachadorConWifi(EntregaPorWifi(transporteLan, EntregasEnMemoria(), cliente)).despacharEnFondo(
            venueId = "venue-1",
            orderNumber = "1234",
            pedidos = listOf(
                ComandaDispatcher.Pedido(listOf(cafe), "Mesa 5 · Aperitivos"),
                ComandaDispatcher.Pedido(listOf(limonada), "Mesa 5 · Principales"),
            ),
            servidorLaTiene = true,
            origenDelFolio = "round:rk",
        )
        runBlocking { withTimeout(5_000) { ronda.join() } }

        assertEquals("el tiempo 2 salió en papel de respaldo", listOf(listOf("st_barra")), planes.map { p -> p.map { it.stationId } })
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    /** Una ronda de UN solo tiempo sí cubre su folio entero con el papel: se marca igual que hoy. */
    @Test
    fun `P1 una ronda de un solo tiempo sin acuse sale en papel y SI marca su folio`() {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        imprimeTodo(mutableListOf(), mutableListOf())
        val cliente = mockk<ClienteDeComandas> { coEvery { entregar(pantallaBarra, any(), any()) } returns false }
        val marca = slot<JsonObject>()
        coEvery { cola.enqueue("venue-1", "KDS_TICKET_MARK", capture(marca), any(), false) } returns "m-1"

        val ronda = despachadorConWifi(EntregaPorWifi(transporteLan, EntregasEnMemoria(), cliente)).despacharEnFondo(
            venueId = "venue-1",
            orderNumber = "1234",
            pedidos = listOf(ComandaDispatcher.Pedido(listOf(cafe, limonada), "Mesa 5")),
            servidorLaTiene = true,
            origenDelFolio = "round:rk",
        )
        runBlocking { withTimeout(5_000) { ronda.join() } }

        assertEquals("round:rk:st_barra", marca.captured["sourceKey"]!!.jsonPrimitive.content)
        coVerify(exactly = 1) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    /**
     * Sin guardado previo (sin WiFi de pantallas) no se sabe qué folios comparten los tiempos: con más de uno, no se marca.
     * Si no, el papel del tiempo 1 marcaba el folio y un papel del tiempo 2 que no saliera quedaba escondido de la pantalla.
     */
    @Test
    fun `P1 sin guardado previo una ronda de dos tiempos no marca`() {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        imprimeTodo(mutableListOf(), mutableListOf())
        val sinWifi = ComandaDispatcher(
            printConfigRepository,
            ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
            printerService,
            cola,
        )

        val ronda = sinWifi.despacharEnFondo(
            venueId = "venue-1",
            orderNumber = "1234",
            pedidos = listOf(
                ComandaDispatcher.Pedido(listOf(cafe), "Mesa 5 · Aperitivos"),
                ComandaDispatcher.Pedido(listOf(limonada), "Mesa 5 · Principales"),
            ),
            servidorLaTiene = false,
            origenDelFolio = "round:rk",
        )
        runBlocking { withTimeout(5_000) { ronda.join() } }

        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    // MARK: - Codex 3.6 (#4): una sola config para toda la ronda

    private val deA = PrintConfig(
        stations = listOf(StationInfo(id = "st_a", name = "Cocina A", printerId = "pr_a", active = true)),
        defaultStationId = "st_a",
    )
    private val deB = PrintConfig(
        stations = listOf(StationInfo(id = "st_b", name = "Cocina B", printerId = "pr_b", active = true)),
        defaultStationId = "st_b",
    )

    /** La config vigente pasa a la de la OTRA sucursal después de la primera lectura (el mesero cambió de local); la guardada es de cada una. */
    private fun laSucursalCambiaTrasLaPrimeraLectura() {
        var lecturas = 0
        every { printConfigRepository.getCurrentConfig() } answers { if (lecturas++ == 0) deA else deB }
        coEvery { printConfigRepository.savedConfig("venue-1") } returns deA
    }

    /**
     * El tiempo 1 puede insistir ~1 min contra una impresora apagada, y en ese minuto se puede cambiar de sucursal. Antes
     * cada tiempo releía la config global y el tiempo 2 salía por las impresoras de la otra sucursal (y su papel, si no
     * salía, se perdía sin «Volver a imprimir»). La tablet sigue físicamente en la sucursal de la ronda: toda la ronda sale
     * con la config con que se ruteó.
     */
    @Test
    fun `P2 sin pantallas un cambio de sucursal a media ronda no manda el segundo tiempo a la otra`() {
        laSucursalCambiaTrasLaPrimeraLectura()
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())
        val sinWifi = ComandaDispatcher(
            printConfigRepository,
            ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
            printerService,
            cola,
        )

        val ronda = sinWifi.despacharEnFondo(
            venueId = "venue-1",
            orderNumber = "1234",
            pedidos = listOf(
                ComandaDispatcher.Pedido(listOf(taco), "Mesa 5 · Aperitivos"),
                ComandaDispatcher.Pedido(listOf(limonada), "Mesa 5 · Principales"),
            ),
        )
        runBlocking { withTimeout(5_000) { ronda.join() } }

        assertEquals(listOf(listOf("st_a"), listOf("st_a")), planes.map { p -> p.map { it.stationId } })
    }

    @Test
    fun `P2 con la ronda guardada de antemano el segundo tiempo sale con la misma config que el primero`() {
        laSucursalCambiaTrasLaPrimeraLectura()
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())
        val cliente = mockk<ClienteDeComandas> { coEvery { entregar(any(), any(), any()) } returns false }

        val ronda = despachadorConWifi(EntregaPorWifi(transporteLan, EntregasEnMemoria(), cliente)).despacharEnFondo(
            venueId = "venue-1",
            orderNumber = "1234",
            pedidos = listOf(
                ComandaDispatcher.Pedido(listOf(taco), "Mesa 5 · Aperitivos"),
                ComandaDispatcher.Pedido(listOf(limonada), "Mesa 5 · Principales"),
            ),
            servidorLaTiene = true,
            origenDelFolio = "round:rk",
        )
        runBlocking { withTimeout(5_000) { ronda.join() } }

        assertEquals(listOf(listOf("st_a"), listOf("st_a")), planes.map { p -> p.map { it.stationId } })
    }

    // MARK: - hz:d97109a2:D6: un tiempo no espera a la impresora apagada de otro

    /**
     * La ronda con el `ComandaPrinter` REAL: [papel] anota cada hoja («T1 · Cocina»), cada intento que truena («✗ T1 · Barra») y cada
     * espera. [truena] recibe la dirección de la impresora y qué número de hoja se le pide.
     */
    private inner class CocinaPorRed(
        config: PrintConfig,
        wifi: EntregaPorWifi? = null,
        private val truena: (direccion: String, hoja: Int) -> Boolean,
        private val alEsperar: suspend () -> Unit = {},
    ) {
        val papel = java.util.concurrent.CopyOnWriteArrayList<String>()
        val estados = java.util.concurrent.CopyOnWriteArrayList<EstadoDeComanda>()
        private val pedidas = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private val despachador = ComandaDispatcher(
            printConfigRepository,
            ReintentoDeComanda(ComandaPrinter(printerService), esperar = { papel += "espera"; alEsperar() }, reporteDeComandas = mockk(relaxed = true)),
            printerService, cola, wifi,
        )

        init {
            every { printConfigRepository.getCurrentConfig() } returns config
            coEvery { printerService.printKitchenTicket(any(), any()) } answers {
                val ticket = firstArg<KitchenTicketData>()
                val impresora = secondArg<com.avoqado.pos.printing.data.model.SavedPrinter>()
                val hoja = "${ticket.orderType} · ${ticket.stationName ?: impresora.name}"
                if (truena(impresora.address, pedidas.merge(impresora.address, 1, Int::plus)!!)) {
                    papel += "✗ $hoja"
                    throw java.io.IOException("no contesta")
                }
                papel += hoja
            }
        }

        /** Cada lista de renglones es un tiempo: «T1», «T2»… */
        fun despachar(vararg tiempos: List<RoutableItem>, alCambiarEstado: (EstadoDeComanda) -> Unit = {}) = despachador.despacharEnFondo(
            venueId = "venue-1", orderNumber = "1234",
            pedidos = tiempos.mapIndexed { i, renglones -> ComandaDispatcher.Pedido(renglones, "T${i + 1}", omitirSinComanda = true) },
            servidorLaTiene = true, origenDelFolio = "round:rk",
            alCambiarEstado = { estados += it; alCambiarEstado(it) },
        )

        fun despacharYEsperar(vararg tiempos: List<RoutableItem>, alCambiarEstado: (EstadoDeComanda) -> Unit = {}) = runBlocking {
            withTimeout(5_000) { despachar(*tiempos, alCambiarEstado = alCambiarEstado).join() }
        }
    }

    private val cocinaYBarraPorRed by lazy {
        conCocinaYBarra.copy(
            printers = listOf(
                com.avoqado.pos.printing.routing.PrinterInfo(id = "pr_1", name = "Cocina", connectionType = "NETWORK", address = "10.0.0.1:9100"),
                com.avoqado.pos.printing.routing.PrinterInfo(id = "pr_2", name = "Barra", connectionType = "NETWORK", address = "10.0.0.2:9100"),
            ),
        )
    }
    private val barraApagada = { direccion: String, _: Int -> direccion == "10.0.0.2" }

    @Test
    fun `P1 D6 con Barra apagada el segundo tiempo sale en Cocina antes de insistir con Barra`() {
        val red = CocinaPorRed(cocinaYBarraPorRed, truena = barraApagada)

        red.despacharYEsperar(listOf(tacoCocina, cafe), listOf(tacoCocina))

        assertEquals(listOf("T1 · Cocina", "✗ T1 · Barra", "T2 · Cocina"), red.papel.take(3))
        assertEquals("lo demás es insistir con Barra, sin repetir Cocina", List(5) { listOf("espera", "✗ T1 · Barra") }.flatten(), red.papel.drop(3))
    }

    @Test
    fun `P1 D6 si Barra revive entre dos tiempos, el segundo no se le adelanta al primero`() {
        val red = CocinaPorRed(cocinaYBarraPorRed, truena = { direccion, hoja -> direccion == "10.0.0.2" && hoja == 1 })

        red.despacharYEsperar(listOf(cafe), listOf(tacoCocina, limonada), listOf(limonada))

        assertEquals(listOf("✗ T1 · Barra", "T2 · Cocina", "espera", "T1 · Barra", "T2 · Barra", "T3 · Barra"), red.papel)
        assertEquals(3, red.estados.count { it == EstadoDeComanda.Salio })
    }

    @Test
    fun `P1 D6 lo que no salio se avisa por tiempo, con su trabajo, y cada uno insiste lo de siempre`() {
        val red = CocinaPorRed(cocinaYBarraPorRed, truena = barraApagada)

        red.despacharYEsperar(listOf(tacoCocina, cafe), listOf(tacoCocina, limonada))

        assertEquals(listOf("T1 · Cocina", "T2 · Cocina"), red.papel.filter { it.endsWith("Cocina") })
        assertEquals(List(6) { "✗ T1 · Barra" } + List(6) { "✗ T2 · Barra" }, red.papel.filter { it.startsWith("✗") })
        val noSalio = red.estados.filterIsInstance<EstadoDeComanda.NoSalio>()
        assertEquals(listOf("T1" to listOf("barra"), "T2" to listOf("barra")), noSalio.map { e -> e.trabajo!!.orderType to e.trabajo!!.planes.map { it.stationId } })
        assertEquals(listOf(listOf("Barra"), listOf("Barra")), noSalio.map { it.estaciones })
        assertEquals("salió una parte: Cocina", listOf(true, true), noSalio.map { it.algoSalio })
        assertEquals((2..6).toList() + (2..6).toList(), red.estados.filterIsInstance<EstadoDeComanda.Insistiendo>().map { it.intento })
    }

    @Test
    fun `P1 D6 la copia que ya salio no se repite aunque otro tiempo se imprima en medio`() {
        val config = cocinaYBarraPorRed.copy(stations = cocinaYBarraPorRed.stations.map { if (it.id == "barra") it.copy(copies = 2) else it })
        val red = CocinaPorRed(config, truena = { direccion, hoja -> direccion == "10.0.0.2" && hoja == 2 })

        red.despacharYEsperar(listOf(cafe), listOf(tacoCocina, limonada))

        assertEquals(listOf("T1 · Barra", "✗ T1 · Barra", "T2 · Cocina", "espera", "T1 · Barra", "T2 · Barra", "T2 · Barra"), red.papel)
    }

    @Test
    fun `P1 D6 sin estaciones y con dos impresoras de cocina, la que sirve recibe los dos tiempos sin esperar`() {
        fun impresora(id: String, nombre: String, ip: String) = com.avoqado.pos.printing.data.model.SavedPrinter(
            id = id, name = nombre, connectionType = "wifi", address = ip, port = 9100, roles = listOf("kitchen"), autoPrintKitchenTickets = true,
        )
        every { printerService.getPrinters(com.avoqado.pos.printing.data.model.PrinterRole.KITCHEN) } returns
            listOf(impresora("a", "Fría", "10.0.0.1"), impresora("b", "Caliente", "10.0.0.2"))
        val red = CocinaPorRed(sinEstaciones, truena = { direccion, hoja -> direccion == "10.0.0.2" && hoja == 1 })

        red.despacharYEsperar(listOf(taco), listOf(cafe))

        assertEquals(listOf("T1 · Fría", "✗ T1 · Caliente", "T2 · Fría", "espera", "T1 · Caliente", "T2 · Caliente"), red.papel)
    }

    @Test
    fun `P1 D6 un tiempo que truena a media insistencia no deja a los demas sin su turno`() {
        val red = CocinaPorRed(cocinaYBarraPorRed, truena = { direccion, hoja -> direccion == "10.0.0.2" && hoja == 1 })

        red.despacharYEsperar(listOf(cafe), listOf(limonada)) { if (it is EstadoDeComanda.Insistiendo) throw IllegalStateException("el aviso tronó") }

        assertEquals(listOf("✗ T1 · Barra", "T2 · Barra"), red.papel)
        assertEquals(listOf("T1"), red.estados.filterIsInstance<EstadoDeComanda.NoSalio>().single().estaciones)
    }

    @Test
    fun `P1 D6 cancelar la ronda mientras el primer tiempo insiste suelta las filas de los dos`() {
        val tabla = EntregasEnMemoria()
        val insistiendo = CompletableDeferred<Unit>()
        val cliente = mockk<ClienteDeComandas> { coEvery { entregar(any(), any(), any()) } returns false }
        val config = conBarraSoloPantalla.copy(printers = cocinaYBarraPorRed.printers)
        val red = CocinaPorRed(
            config, EntregaPorWifi(transporteLan, tabla, cliente), truena = { _, _ -> true },
            alEsperar = { insistiendo.complete(Unit); awaitCancellation() },
        )

        runBlocking {
            withTimeout(5_000) {
                val ronda = red.despachar(listOf(cafe), listOf(limonada))
                insistiendo.await()
                ronda.cancelAndJoin()
            }
        }

        assertEquals(setOf("round:rk:st_barra|oi_2", "round:rk:st_barra|oi_4"), tabla.filas.keys.toSet())
        assertTrue("las dos quedan para el replay", tabla.filas.values.all { it.soltadaEnMillis != null })
    }

    // MARK: - D28 (18-nov-2026): la estación con impresora Y pantalla saca su comanda UNA sola vez

    /** Preparación por producto (Pro): todo renglón lleva `preparationVersion = 1`; «Inmediato» sí sale en papel. */
    private val cafePorProducto = cafe.copy(
        serviceCourse = com.avoqado.pos.pos.data.model.ServiceCourseSnapshot("immediate", "Inmediato", "IMMEDIATE", preparationVersion = 1),
    )
    private val barraConImpresoraYPantalla = PrintConfig(
        stations = listOf(StationInfo(id = "st_barra", name = "Barra", printerId = "pr_2", active = true, hasKitchenDisplay = true)),
        productOverrides = listOf(ProductOverride(productId = "prod_cafe", printStationId = "st_barra")),
        defaultStationId = "st_barra",
    )

    /** El disco de la libreta (`SharedPreferences` en ANDROID, un archivo en WINDOWS): puede negarse a escribir. */
    private class AlmacenEnMemoria : com.avoqado.pos.printing.data.AlmacenDeTexto {
        var aceptaEscrituras = true
        private var texto: String? = null
        override fun leer() = texto
        override fun escribir(texto: String): Boolean = aceptaEscrituras.also { if (it) this.texto = texto }
        override fun borrar() { texto = null }
    }

    /**
     * El ensayo del 17-nov, con la caja REAL: despachador, entrega por WiFi sobre la tabla en memoria, la libreta
     * (`ComandasPendientesStore`) con su reloj (`ReplayDeComandasPendientes`) y el reloj del replay de entregas. La impresora
     * sin papel y la pantalla sin contestar. [hojas] anota cada hoja que SÍ sale: su estación y si es de RESPALDO.
     * [tabla] y [almacen] sobreviven a un reinicio de la caja: pásalos a otra cocina para simularlo.
     */
    private inner class CocinaDelEnsayo(
        config: PrintConfig,
        val tabla: EntregasEnMemoria = EntregasEnMemoria(),
        val almacen: AlmacenEnMemoria = AlmacenEnMemoria(),
        /** Lo que pasa cada vez que el despacho espera para insistir. */
        alEsperar: () -> Unit = {},
    ) {
        var impresoraPrendida = false
        /** Estaciones cuya impresora «no existe» en este intento (la integrada desconectada): sus planes se SALTAN. */
        var sinImpresora: Set<String> = emptySet()
        /** Tampoco hay impresora de la caja donde saque el RESPALDO. */
        var sinCaja = false
        /** La caja tiene su impresora de cocina: ahí cae la hoja de una estación que ya no existe, como en `ComandaPrinter`. */
        var hayCocinaLocal = false
        /** Estaciones cuya impresora TRUENA aunque la impresora en general esté prendida. */
        var tronando: Set<String> = emptySet()
        var pantallaContesta = false
        /** La pantalla que sigue apagada aunque las demás contesten. */
        var apagada: LanPeer? = null
        val hojas = mutableListOf<Pair<String?, Boolean>>()
        /** Lo que pasa UNA vez, mientras sale la siguiente hoja (p. ej., la libreta imprime otra mientras la pasada avanza). */
        var alImprimir: (suspend () -> Unit)? = null
        private val cliente = mockk<ClienteDeComandas> {
            coEvery { entregar(any(), any(), any()) } answers { pantallaContesta && firstArg<LanPeer>() != apagada }
            coEvery { ofrecer(any(), any(), any()) } answers {
                if (pantallaContesta && firstArg<LanPeer>() != apagada) RespuestaDePantalla.ACUSE else RespuestaDePantalla.SILENCIO
            }
        }
        val wifi = EntregaPorWifi(transporteLan, tabla, cliente)
        /** La ronda insiste lo de siempre (`despacharEnFondo` no acota los intentos), pero sin esperas reales. */
        val despachador = ComandaDispatcher(
            printConfigRepository,
            ReintentoDeComanda(comandaPrinter, esperar = { alEsperar() }, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
            printerService, cola, wifi,
        )
        private val candado = com.avoqado.pos.printing.data.CandadoDeCierres()
        val libreta = ComandasPendientesStore(almacen, wifi, candado).apply { cargar("venue-1") }
        private val relojDeLaLibreta = com.avoqado.pos.printing.data.ReplayDeComandasPendientes(libreta, despachador)
        private val sesion = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" }
        private val pantallas = pantallasAlDia(tabla, cliente, sesion)
        private val replay = ReplayDeEntregasKds(tabla, wifi, despachador, cola, libreta, sesion, pantallas, candado)

        init {
            every { printConfigRepository.getCurrentConfig() } returns config
            // Los 9 parámetros: con menos, una hoja con encabezado («ATRASADA») caía en el simulacro de `setup`, que siempre «imprime».
            coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                val planes = firstArg<List<TicketPlan>>()
                val cfg = secondArg<PrintConfig>()
                alImprimir?.also { alImprimir = null }?.invoke()
                fun estacion(p: TicketPlan) = cfg.stations.firstOrNull { it.id == p.stationId }
                // Como `ComandaPrinter`: una estación que ya no existe se llama «SIN ESTACIÓN».
                fun nombre(p: TicketPlan) = estacion(p)?.name ?: "SIN ESTACIÓN"
                if (!impresoraPrendida) {
                    ComandaPrinter.Result(
                        attempted = planes.size, printed = 0, skippedNoPrinter = 0, lastError = "sin papel",
                        failedStations = planes.map(::nombre), failedPlans = planes,
                    )
                } else {
                    // Sin estación (la borraron) o sin impresora, y sin cocina local: se SALTA, como `ComandaPrinter`. La hoja de
                    // RESPALDO no se salta: cae a la impresora de la caja (`ComandaPrinter`, «el ÚLTIMO papel que hay»).
                    val (saltadas, resto) = planes.partition { p ->
                        (estacion(p) == null && !hayCocinaLocal) || (p.stationId in sinImpresora && (sinCaja || estacion(p)?.respaldoLocal != true))
                    }
                    val (truenan, salen) = resto.partition { it.stationId in tronando }
                    salen.forEach { p -> hojas += p.stationId to (estacion(p)?.respaldoLocal == true) }
                    ComandaPrinter.Result(
                        attempted = planes.size, printed = salen.size, skippedNoPrinter = saltadas.size,
                        lastError = if (truenan.isEmpty()) null else "sin papel",
                        failedStations = truenan.map(::nombre), skippedStations = saltadas.map(::nombre),
                        failedPlans = truenan, skippedPlans = saltadas, hojas = salen.size,
                    )
                }
            }
        }

        /**
         * La venta de mostrador: la impresora truena y la pantalla no acusa. El `NoSalio` va a la libreta dentro del despacho,
         * como lo guarda `PaymentFlowViewModel.aplicarEstadoDeComanda`. [guardadaEn]: la hora del aparato al guardarla.
         */
        suspend fun despachar(
            lineas: List<RoutableItem> = listOf(cafePorProducto),
            guardadaEn: Long = System.currentTimeMillis(),
            orderNumber: String = "1234",
            folio: String = "sale:ext-1",
        ) =
            despachador.dispatch(
                venueId = "venue-1", lines = lineas, orderNumber = orderNumber, orderType = "En tienda",
                maxIntentos = 1, servidorLaTiene = true, origenDelFolio = folio,
                alCambiarEstado = { e -> if (e is EstadoDeComanda.NoSalio) libreta.guardar(e, guardadaEn) },
            ) as EstadoDeComanda.NoSalio

        /**
         * Una ronda de Mesas, el camino del ensayo: los tiempos en fondo, uno tras otro. Como `avisarComandaDeRonda`, el `NoSalio`
         * con trabajo va a la libreta ANTES de que el despacho regrese.
         */
        fun despacharRonda(pedidos: List<ComandaDispatcher.Pedido>, folio: String = "round:rk") = runBlocking {
            withTimeout(5_000) {
                despachador.despacharEnFondo(
                    venueId = "venue-1", orderNumber = "1234", pedidos = pedidos, servidorLaTiene = true, origenDelFolio = folio,
                    alCambiarEstado = { e -> if (e is EstadoDeComanda.NoSalio && e.trabajo != null) libreta.guardar(e) },
                ).join()
            }
        }

        /** La caja no tiene en qué imprimir: ni la de Barra ni una donde saque el RESPALDO. */
        fun sinUnaImpresora() = apply { impresoraPrendida = true; sinImpresora = setOf("st_barra"); sinCaja = true }

        /** Un tic del reloj de la libreta: reimprime lo vigente y, si salió, lo suelta. `null` = no tenía nada que mandar. */
        suspend fun laLibretaImprime(): EstadoDeComanda? = relojDeLaLibreta.intentarAhora()

        /** «Ya la canté» sobre la comanda que se enseña. */
        suspend fun cantar() { libreta.yaLaCante()?.join() }

        /** Un tic del reloj de las entregas que toca papel (cada minuto): primero la pantalla y después la hoja. */
        suspend fun tic(arranqueDelProceso: Long = 0L, ahora: Long = System.currentTimeMillis()) {
            pantallas.pasada("venue-1", arranqueDelProceso, ahora)
            replay.quitarAvisosQueYaLlegaron("venue-1")
            replay.reproducirAlAbrir("venue-1", arranqueDelProceso = arranqueDelProceso)
        }

        /** La primera pasada tras reiniciar: las filas que encuentra son del proceso anterior, también las que nadie soltó. */
        suspend fun ticAlReabrir() = tic(arranqueDelProceso = Long.MAX_VALUE)

        /** Nadie espera nada: de cada fila sólo queda la prueba de que su pantalla ya la tiene y su hoja sobra (dura lo que la hoja en la libreta, 8 h). */
        fun pruebas(): List<String> = tabla.filas.values.onEach { assertNotNull(it.entregaId, it.respaldoQueSobra()) }.map { it.stationId }

        /** ¿Cada fila de la tabla conserva su papel? */
        fun filasConPapel(): List<Boolean> = tabla.filas.values.sortedBy { it.entregaId }.map { f ->
            Json { ignoreUnknownKeys = true }.decodeFromString(TrabajoPendiente.serializer(), f.trabajoJson).planes.isNotEmpty()
        }
    }

    @Test
    fun `P1 D28 impresora y pantalla - si la impresora falla y la pantalla no contesta sale UNA sola hoja y sin RESPALDO`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.despachar()
        cocina.tic() // la libreta la tiene: el replay espera

        cocina.impresoraPrendida = true
        assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())
        cocina.tic()
        cocina.tic()

        assertEquals("una sola hoja de Barra, la de la libreta, sin encabezado de respaldo", listOf("st_barra" to false), cocina.hojas)
        assertEquals("la fila sigue, sólo para la pantalla, y ya sin papel", listOf(false), cocina.filasConPapel())
    }

    @Test
    fun `P1 D28 impresora y pantalla - cuando la pantalla vuelve el replay le entrega la tarjeta y borra la fila sin papel`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.despachar()
        cocina.impresoraPrendida = true
        assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())
        cocina.tic() // la pantalla sigue apagada

        cocina.pantallaContesta = true
        cocina.tic()

        assertEquals(listOf("st_barra" to false), cocina.hojas)
        assertTrue("la tarjeta llegó a la pantalla: la fila se borra", cocina.tabla.filas.isEmpty())
    }

    /** Codex r6 #2: la impresora sigue apagada y la libreta tiene el papel; la pantalla ya contesta y recibe el pedido sin esperarlo. */
    @Test
    fun `P1 impresora y pantalla - el papel que se debe no detiene a la pantalla`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.despachar()

        cocina.pantallaContesta = true
        cocina.tic()
        assertTrue("la pantalla ya lo tiene", cocina.tabla.filas.values.single().enSuPantalla)
        assertEquals("y el papel se sigue debiendo", 1, cocina.libreta.pendientes.value.size)

        cocina.impresoraPrendida = true
        assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())
        cocina.tic()
        assertEquals(listOf("st_barra" to false), cocina.hojas)
        assertTrue("salió su hoja y la tiene su pantalla: ya no falta nada", cocina.tabla.filas.isEmpty())
    }

    /** hz:74e85c6b:D2 (Codex plan r2 #12): la libreta se quedó sin su hoja (disco lleno, reinicio). Que la pantalla la tenga no la da por salida. */
    @Test
    fun `P1 impresora y pantalla - la hoja propia sale aunque su pantalla ya tenga la comanda`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.despachar()
        cocina.libreta.limpiar()
        cocina.pantallaContesta = true
        cocina.tic()
        assertTrue(cocina.tabla.filas.values.single().enSuPantalla)
        cocina.libreta.limpiar() // la pasada la intentó con la impresora apagada y la apuntó

        cocina.impresoraPrendida = true
        cocina.tic()
        cocina.tic()
        assertEquals("UNA hoja", 1, cocina.hojas.size)
        assertTrue(cocina.tabla.filas.isEmpty())
    }

    /**
     * hz:74e85c6b:D2 (Codex plan r2 #3): la impresora de la caja estaba apagada y la libreta debía la hoja de RESPALDO. Prenden la pantalla y
     * la recibe: esa hoja ya sobra, aunque la caja se reinicie antes de que la libreta se entere.
     */
    @Test
    fun `P1 cuando su pantalla la recibe la hoja de RESPALDO que debia la libreta ya no sale, tampoco tras reiniciar`() = runTest {
        for (reinicia in listOf(false, true)) {
            val antes = CocinaDelEnsayo(conBarraSoloPantalla)
            antes.despachar()
            assertEquals(1, antes.libreta.pendientes.value.size)
            antes.pantallaContesta = true
            antes.tic()

            val despues = if (reinicia) CocinaDelEnsayo(conBarraSoloPantalla, tabla = antes.tabla, almacen = antes.almacen) else antes
            despues.impresoraPrendida = true
            assertEquals("reinicia=$reinicia", EstadoDeComanda.Salio, despues.laLibretaImprime())
            despues.ticAlReabrir()
            assertEquals("reinicia=$reinicia", emptyList<Pair<String?, Boolean>>(), despues.hojas)
            assertEquals("reinicia=$reinicia: el aviso se quita", emptyList<EstadoDeComanda.NoSalio>(), despues.libreta.pendientes.value)
        }
    }

    // Codex código r1 #7: cada hoja de respaldo se revisa justo antes de empezarla, no una vez por trabajo.

    /** Dos hojas de la misma venta en la libreta. Soltarla entera dejaría a Postres sin nada; mandarla entera la repetiría en Barra. */
    @Test
    fun `P1 la libreta saca solo la hoja de la estacion que no la tiene en su pantalla, aunque la reciba mientras sale la otra`() = runTest {
        for (mientrasSaleLaOtra in listOf(false, true)) {
            val cocina = CocinaDelEnsayo(barraDePantallaYPostres)
            cocina.despachar(listOf(cafe, pastel))
            cocina.pantallaContesta = true
            if (mientrasSaleLaOtra) cocina.alImprimir = { cocina.tic() } else cocina.tic()
            cocina.impresoraPrendida = true

            assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())
            cocina.tic()

            assertEquals("mientras=$mientrasSaleLaOtra", listOf("st_postres" to false), cocina.hojas)
            assertEquals("mientras=$mientrasSaleLaOtra", emptyList<EstadoDeComanda.NoSalio>(), cocina.libreta.pendientes.value)
            assertEquals("Barra la tiene en su pantalla y Postres en papel", listOf("st_barra"), cocina.pruebas())
        }
    }

    @Test
    fun `P1 si la base no deja revisar su pantalla la hoja de respaldo espera a la siguiente vuelta y la otra sale`() = runTest {
        val cocina = CocinaDelEnsayo(barraDePantallaYPostres)
        cocina.despachar(listOf(cafe, pastel))
        cocina.pantallaContesta = true
        cocina.tic() // su pantalla ya la tiene
        cocina.impresoraPrendida = true
        cocina.tabla.fallaDelVenue = true
        cocina.laLibretaImprime()
        assertEquals(listOf("st_postres" to false), cocina.hojas)
        assertEquals(listOf("st_barra"), cocina.libreta.pendientes.value.single().trabajo!!.planes.map { it.stationId })

        cocina.tabla.fallaDelVenue = false
        assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())
        assertEquals("la de Barra ya no hacía falta", listOf("st_postres" to false), cocina.hojas)
        assertEquals(listOf("st_barra"), cocina.pruebas())
    }

    /** En vivo, la duda se resuelve imprimiendo: nadie la ha intentado todavía. */
    @Test
    fun `P1 en la venta en vivo la hoja de respaldo sale aunque la base no deje revisar su pantalla`() = runTest {
        val cocina = CocinaDelEnsayo(conBarraSoloPantalla)
        cocina.impresoraPrendida = true
        cocina.tabla.fallaDelVenue = true
        assertEquals(EstadoDeComanda.Salio, cocina.despachador.dispatch(
            venueId = "venue-1", lines = listOf(cafe), orderNumber = "1234", orderType = "En tienda", servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        ))
        assertEquals(listOf("st_barra" to true), cocina.hojas)
    }

    /**
     * Codex código r1 #6: la impresora de respaldo está apagada y la caja insiste casi un minuto. La cocina prende su pantalla en ese rato:
     * la recibe sin esperar a que la caja se rinda, y su hoja ya no sale ni se marca (la marca la escondería de la pantalla que la tiene).
     */
    @Test
    fun `P1 si la pantalla se prende mientras la caja insiste con la impresora la recibe y su hoja ya no sale ni se marca`() = runTest {
        for (producto in listOf(cafe, cafePorProducto)) {
            lateinit var cocina: CocinaDelEnsayo
            var esperas = 0
            cocina = CocinaDelEnsayo(conBarraSoloPantalla, alEsperar = {
                if (++esperas == 3) runBlocking {
                    cocina.pantallaContesta = true
                    cocina.tic(ahora = System.currentTimeMillis() + 19_000)
                    cocina.impresoraPrendida = true
                }
            })

            assertEquals(EstadoDeComanda.Salio, cocina.despachador.dispatch(
                venueId = "venue-1", lines = listOf(producto), orderNumber = "1234", orderType = "En tienda", servidorLaTiene = true, origenDelFolio = "sale:ext-1",
            ))

            assertEquals("en cuanto la tiene su pantalla se deja de insistir", 3, esperas)
            assertEquals(emptyList<Pair<String?, Boolean>>(), cocina.hojas)
            assertEquals("no queda nada pendiente", listOf("st_barra"), cocina.pruebas())
        }
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    // Codex código r2 #6 y #7: la prueba de que su pantalla ya la tiene dura lo mismo que la hoja que puede salir. Nadie la borra antes.

    /** Barra ya la tiene en su pantalla y su hoja se revisa al último; alguien toca «Ya la canté» mientras sale la de Postres. */
    @Test
    fun `P1 Ya la cante mientras sale otra hoja no revive la que ya tiene su pantalla`() = runTest {
        for (producto in listOf(cafe, cafePorProducto)) {
            val cocina = CocinaDelEnsayo(barraDePantallaYPostres)
            cocina.despachar(listOf(producto, pastel))
            cocina.pantallaContesta = true
            cocina.tic()
            cocina.impresoraPrendida = true
            cocina.alImprimir = { cocina.cantar(); cocina.tic() }

            cocina.laLibretaImprime()
            cocina.tic()

            assertEquals(producto.toString(), listOf("st_postres" to false), cocina.hojas)
            assertEquals(emptyList<EstadoDeComanda.NoSalio>(), cocina.libreta.pendientes.value)
        }
    }

    /**
     * Dos estaciones «sólo pantalla» y la impresora apagada. La caja insiste; Barra se prende y la recibe; prenden la impresora y la app se cierra
     * mientras sale la de Postres. En disco la libreta todavía debe las dos: al abrir sólo sale la de Postres.
     */
    @Test
    fun `P1 si la app se cierra mientras insiste, al abrir no sale la hoja que ya tiene su pantalla`() {
        val config = conBarraSoloPantalla.copy(
            stations = conBarraSoloPantalla.stations + StationInfo(id = "st_postres", name = "Postres", active = true, hasKitchenDisplay = true),
            productOverrides = conBarraSoloPantalla.productOverrides + ProductOverride(productId = "prod_postre", printStationId = "st_postres"),
        )
        val pantallaPostres = LanPeer("postres", "10.0.0.6", 9000, kdsStations = setOf("st_postres"))
        every { transporteLan.pantallasDe("st_postres") } returns listOf(pantallaPostres)
        for (producto in listOf(cafe, cafePorProducto)) {
            val tabla = EntregasEnMemoria()
            val disco = AlmacenEnMemoria()
            lateinit var antes: CocinaDelEnsayo
            antes = CocinaDelEnsayo(config, alEsperar = {
                if (!antes.pantallaContesta) runBlocking {
                    antes.pantallaContesta = true
                    antes.tic(ahora = System.currentTimeMillis() + 19_000)
                    antes.impresoraPrendida = true
                    antes.alImprimir = { tabla.filas.putAll(antes.tabla.filas); antes.almacen.leer()?.let { disco.escribir(it) } }
                }
            })
            antes.apagada = pantallaPostres
            antes.despacharRonda(listOf(ComandaDispatcher.Pedido(listOf(producto, pastel), "T1", hoja = antes.libreta.hoja())))
            assertEquals("antes de cerrarse", listOf("st_postres" to true), antes.hojas)

            val despues = CocinaDelEnsayo(config, tabla = tabla, almacen = disco)
            despues.impresoraPrendida = true
            runBlocking {
                despues.ticAlReabrir()
                despues.laLibretaImprime()
                despues.tic()
            }
            assertEquals("sólo la que la cocina no tiene", listOf("st_postres" to true), despues.hojas)
        }
    }

    /** Quitan la estación en el panel cuando su pantalla ya la recibió: sin estación, la caja tomaba su hoja de respaldo por una propia. */
    @Test
    fun `P1 la hoja de respaldo que ya tiene su pantalla tampoco sale si despues quitan la estacion`() = runTest {
        for (cocinaLocal in listOf(false, true)) {
            val cocina = CocinaDelEnsayo(conBarraSoloPantalla)
            cocina.despachar()
            cocina.pantallaContesta = true
            cocina.tic()
            every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla.copy(stations = conBarraSoloPantalla.stations - barraSoloPantalla)
            cocina.impresoraPrendida = true
            cocina.hayCocinaLocal = cocinaLocal

            assertEquals("cocinaLocal=$cocinaLocal", EstadoDeComanda.Salio, cocina.laLibretaImprime())
            assertEquals("cocinaLocal=$cocinaLocal", emptyList<Pair<String?, Boolean>>(), cocina.hojas)
        }
    }

    /** La de una estación con impresora y pantalla se debe siempre: que su pantalla la tenga no la quita, tampoco sin la estación. */
    @Test
    fun `P1 la hoja propia sale aunque su pantalla la tenga y despues quiten la estacion`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.despachar()
        cocina.pantallaContesta = true
        cocina.tic()
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla.copy(stations = conBarraSoloPantalla.stations - barraSoloPantalla)
        cocina.impresoraPrendida = true
        cocina.hayCocinaLocal = true

        assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())
        assertEquals(listOf("st_barra" to false), cocina.hojas)
    }

    /**
     * Codex código r1 #4: la app se cerró entre guardar la copia de la ronda y apuntar sus hojas, y la copia es la que rescata la hoja. Sale
     * igual que en vivo: en SU impresora y con su nombre. De RESPALDO salía en la de Cocina, diciendo que su pantalla no contesta.
     */
    @Test
    fun `P1 la hoja que se rescata de una estacion con impresora y pantalla sale en su impresora`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns cocinaYBarraPorRed.copy(
            stations = cocinaYBarraPorRed.stations.map { it.copy(hasKitchenDisplay = it.id == "barra") }, defaultStationId = "cocina",
        )
        val entregas = slot<List<EntregaKds>>()
        coEvery { entrega.entregar(capture(entregas), any()) } returns emptySet()
        val papel = mutableListOf<Pair<String, String?>>()
        coEvery { printerService.printKitchenTicket(any(), any()) } answers {
            papel += secondArg<SavedPrinter>().address to firstArg<KitchenTicketData>().stationName
            if (papel.size == 1) throw java.io.IOException("no contesta")
        }
        val despachador = ComandaDispatcher(
            printConfigRepository, ReintentoDeComanda(ComandaPrinter(printerService), esperar = { }, reporteDeComandas = mockk(relaxed = true)), printerService, cola, entrega,
        )

        despachador.dispatch(
            venueId = "venue-1", lines = listOf(cafePorProducto), orderNumber = "1234", orderType = "Mesa 5", maxIntentos = 1,
            servidorLaTiene = true, origenDelFolio = "round:rk",
        )
        despachador.reintentar(entregas.captured.single().trabajoDeRespaldo!!, refrescar = false)

        assertEquals(List(2) { "10.0.0.2" to "Barra" }, papel)
    }

    /** Codex código r1 #9: de un solo «Listo» va entera, y así no cabe: ninguna pantalla la va a recibir. La cajera tiene que enterarse. */
    @Test
    fun `P1 una venta que no cabe por el WiFi no promete que le llega sola a su pantalla`() = runTest {
        val cocina = CocinaDelEnsayo(conBarraSoloPantalla).sinUnaImpresora()
        val enorme = List(400) { cafe.copy(orderItemId = "oi_$it", notes = "$it " + "ñ".repeat(100)) }
        assertEquals(ReintentoDeComanda.CAUSA_SIN_IMPRESORA, cocina.despachar(enorme).causa)
    }

    /**
     * hz:74e85c6b:D2: Barra «sólo pantalla», apagada, y la caja sin una sola impresora. Antes decía «revisa la configuración de impresoras»
     * y el aviso se quedaba aunque la comanda ya estuviera en la pantalla.
     */
    @Test
    fun `P1 sin en que imprimirla dice que le llega sola a su pantalla, y al llegar se quita el aviso`() = runTest {
        for (producto in listOf(cafe, cafePorProducto)) {
            val cocina = CocinaDelEnsayo(conBarraSoloPantalla).sinUnaImpresora()
            val noSalio = cocina.despachar(listOf(producto))
            assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, noSalio.causa)
            assertNull("no hay hoja que reenviar", noSalio.trabajo)
            cocina.libreta.avisarSinTrabajo(noSalio, "venue-1") // como Cobrar
            cocina.tic()
            assertEquals("su pantalla sigue apagada", 1, cocina.libreta.pendientes.value.size)

            cocina.pantallaContesta = true
            cocina.tic()
            assertEquals("ya le llegó: nadie tiene que cantarla", emptyList<EstadoDeComanda.NoSalio>(), cocina.libreta.pendientes.value)
            assertTrue(cocina.tabla.filas.isEmpty())
            assertEquals(emptyList<Pair<String?, Boolean>>(), cocina.hojas)
        }
    }

    /** Con el disco lleno nadie se la va a ofrecer después: no se promete. */
    @Test
    fun `P1 si su copia no se pudo guardar no se promete que llega`() = runTest {
        val cocina = CocinaDelEnsayo(conBarraSoloPantalla).sinUnaImpresora()
        cocina.tabla.fallanLosProximos = 1
        assertEquals(ReintentoDeComanda.CAUSA_SIN_IMPRESORA, cocina.despachar().causa)
    }

    /** Codex r8 #3 y r9: quitan la única impresora para cambiarla. Conteste o no su pantalla, la libreta nunca suelta la hoja. */
    @Test
    fun `P1 impresora y pantalla - al quitar la impresora el papel se sigue debiendo conteste o no la pantalla`() = runTest {
        for (contesta in listOf(false, true)) {
            val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
            cocina.despachar()
            cocina.impresoraPrendida = true
            cocina.sinImpresora = setOf("st_barra")
            cocina.sinCaja = true
            cocina.pantallaContesta = contesta
            val debida = cocina.libreta.pendientes.value.single().trabajo
            assertEquals("pantalla=$contesta", debida, (cocina.laLibretaImprime() as EstadoDeComanda.NoSalio).trabajo)
            cocina.tic()
            cocina.tic()
            assertEquals("pantalla=$contesta", emptyList<Pair<String?, Boolean>>(), cocina.hojas)
            assertEquals("pantalla=$contesta: el aviso y «Volver a imprimir» siguen", 1, cocina.libreta.pendientes.value.size)
            cocina.laLibretaImprime() // y sigue ahí, igual, aunque la libreta vuelva a intentar sin impresora
            assertEquals("pantalla=$contesta", debida, cocina.libreta.pendientes.value.single().trabajo)

            cocina.sinImpresora = emptySet() // ya pusieron la nueva
            cocina.laLibretaImprime()
            cocina.tic()
            assertEquals("pantalla=$contesta", listOf("st_barra" to false), cocina.hojas)
        }
    }

    /** Codex r9 #2: la cantaron con la impresora quitada. El acuse de la pantalla, que llega después, no la revive. */
    @Test
    fun `P1 impresora y pantalla - ya la cante con la impresora quitada no la revive el acuse`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.despachar()
        cocina.impresoraPrendida = true
        cocina.sinImpresora = setOf("st_barra")
        cocina.sinCaja = true
        cocina.laLibretaImprime()
        cocina.cantar()

        cocina.pantallaContesta = true
        cocina.tic()
        cocina.sinImpresora = emptySet() // ya pusieron la nueva
        cocina.laLibretaImprime()
        cocina.tic()

        assertEquals(emptyList<Pair<String?, Boolean>>(), cocina.hojas)
        assertEquals(emptyList<EstadoDeComanda.NoSalio>(), cocina.libreta.pendientes.value)
    }

    /** Codex r9 #3: dos rondas de la misma mesa sin impresora. Resolver la primera no le quita nada al aviso de la segunda. */
    @Test
    fun `P1 impresora y pantalla - con la impresora quitada cada ronda conserva su propio aviso`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.despachar(folio = "sale:ext-1")
        cocina.despachar(listOf(cafePorProducto.copy(orderItemId = "oi_segunda")), folio = "sale:ext-2")
        val avisos = cocina.libreta.pendientes.value
        assertEquals(2, avisos.size)
        cocina.impresoraPrendida = true
        cocina.sinImpresora = setOf("st_barra")
        cocina.sinCaja = true
        cocina.pantallaContesta = true
        cocina.laLibretaImprime()
        cocina.tic()
        assertEquals(avisos.map { it.trabajo }, cocina.libreta.pendientes.value.map { it.trabajo })

        cocina.sinImpresora = emptySet()
        cocina.laLibretaImprime()
        assertEquals("una hoja por ronda", listOf("st_barra" to false, "st_barra" to false), cocina.hojas)
    }

    /**
     * El ensayo fue con rondas de Mesas (`despacharEnFondo`). Dos tiempos a la misma estación: «Inmediato» sale en papel y
     * «Principales» (retenido) sólo va a la pantalla. El segundo regresa antes de `cerrarLasDecididas` (no hay papel que decidir)
     * y su fila sólo se suelta con el `soltar(guardadasAntes)` del final: no lleva papel, así que tampoco sale.
     */
    @Test
    fun `P1 D28 una ronda de Mesas de dos tiempos con impresora y pantalla saca UNA sola hoja y la pantalla recibe los dos`() = runBlocking {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        val tacoPrincipal = taco.copy(
            serviceCourse = com.avoqado.pos.pos.data.model.ServiceCourseSnapshot("mains", "Principales", "STANDARD", preparationVersion = 1),
        )
        cocina.despacharRonda(
            listOf(
                ComandaDispatcher.Pedido(listOf(cafePorProducto), "Mesa 5", etiquetaPantalla = "Mesa 5", omitirSinComanda = true),
                ComandaDispatcher.Pedido(listOf(tacoPrincipal), "Mesa 5 · Principales", curso = "Principales", etiquetaPantalla = "Mesa 5", omitirSinComanda = true),
            ),
        )
        assertEquals("sólo el tiempo con papel va a la libreta", 1, cocina.libreta.pendientes.value.size)
        assertTrue("las dos filas quedan soltadas para el replay", cocina.tabla.filas.values.all { it.soltadaEnMillis != null })
        cocina.tic() // la libreta la tiene

        cocina.impresoraPrendida = true
        assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())
        cocina.tic()
        cocina.tic()
        assertEquals("una sola hoja de Barra, la de la libreta, sin encabezado de respaldo", listOf("st_barra" to false), cocina.hojas)
        assertEquals(setOf("round:rk:st_barra|oi_1", "round:rk:st_barra|oi_2"), cocina.tabla.filas.keys.toSet())

        cocina.pantallaContesta = true
        cocina.tic()
        assertEquals(listOf("st_barra" to false), cocina.hojas)
        assertTrue("las dos tarjetas llegaron a la pantalla", cocina.tabla.filas.isEmpty())
    }

    /**
     * Codex código r3: la pasada del replay lee la cola al empezar. Mientras saca la hoja de una anterior (B), la libreta
     * imprime la comanda A y otras 500: la base ya dice que A no lleva papel, pero la memoria la olvidó (tope). Al
     * llegar a A con su copia vieja, el replay relee la fila: no la imprime otra vez, y la fila sigue para la pantalla.
     */
    @Test
    fun `P1 D28 si la libreta imprime una comanda mientras la pasada atiende otra, el replay relee la fila y no la repite`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        // B: una comanda anterior que la libreta perdió: su hoja la saca la pasada (y va primero en la cola).
        cocina.despachar(orderNumber = "1111", folio = "sale:ext-b")
        cocina.libreta.limpiar()
        val idB = "sale:ext-b:st_barra|oi_2"
        cocina.tabla.filas[idB] = cocina.tabla.filas.getValue(idB).let { it.copy(creadaEnMillis = it.creadaEnMillis - 60_000) }
        // A: la comanda del ensayo; la libreta la tiene.
        cocina.despachar()
        val idA = "sale:ext-1:st_barra|oi_2"
        assertEquals(listOf(true, true), cocina.filasConPapel())

        cocina.impresoraPrendida = true
        cocina.alImprimir = {
            assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime()) // sale A: la base la deja sin papel
            cocina.tabla.fallaDelVenue = true
            repeat(EntregaPorWifi.TOPE_DE_PAPELES) { n ->
                cocina.wifi.quitarPapel("venue-1", "OTRA-$n", listOf(TicketPlan("st_barra", false, listOf(ConsolidatedLine("Té", 1, emptyList(), null, listOf("otra_$n"))))))
            }
            cocina.tabla.fallaDelVenue = false
        }
        cocina.tic()

        assertTrue("la memoria ya olvidó a A", !cocina.wifi.papelYaSalio(TrabajoPendiente(
            planes = listOf(TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))),
            config = barraConImpresoraYPantalla, orderNumber = "1234", orderType = "En tienda", serverName = null,
            comboNames = emptyMap(), venueId = "venue-1", orderId = null,
        )))
        assertEquals("A salió una vez, por la libreta, y B una vez, por la pasada", listOf("st_barra" to false, "st_barra" to false), cocina.hojas)
        assertTrue("la fila de A sigue para la pantalla", cocina.tabla.filas.containsKey(idA))
    }

    /** D28 no toca «sólo pantalla»: su papel de respaldo vive en la fila, y el replay lo saca si la libreta no lo tiene. */
    @Test
    fun `P1 D28 una estacion solo pantalla sigue sacando su papel de RESPALDO desde la fila`() = runTest {
        val cocina = CocinaDelEnsayo(conBarraSoloPantalla)
        cocina.despachar()
        cocina.libreta.limpiar() // la libreta no la tiene: la fila es la única dueña de su papel
        cocina.impresoraPrendida = true
        cocina.tic()
        cocina.tic()

        assertEquals("una hoja de RESPALDO de Barra", listOf("st_barra" to true), cocina.hojas)
        assertEquals("hz:74e85c6b:D2: por producto, la copia se queda sin papel para su pantalla", listOf(false), cocina.filasConPapel())
    }

    // MARK: - hz:ffa5d034:D7: la hoja de Barra ya salió y la caja se reinicia mientras insiste con Postres

    private fun PrintConfig.conPostres() = copy(
        stations = stations + StationInfo(id = "st_postres", name = "Postres", printerId = "pr_3", active = true),
        productOverrides = productOverrides + ProductOverride(productId = "prod_postre", printStationId = "st_postres"),
    )
    private val barraDePantallaYPostres = conBarraSoloPantalla.conPostres()
    private val pastel = RoutableItem(orderItemId = "oi_5", productId = "prod_postre", categoryId = null, productName = "Pastel", quantity = 1)

    /**
     * La pantalla de Barra no contesta: su hoja sale de RESPALDO. Postres truena. En la primera espera la caja «se apaga»: se sacan
     * copias de la tabla y de la libreta tal como están en disco en ese instante, y con ellas abre otra caja.
     */
    private fun reinicioMientrasInsisteConPostres(
        vararg tiempos: List<RoutableItem>, config: PrintConfig = barraDePantallaYPostres,
    ): CocinaDelEnsayo {
        val tablaAlApagarse = EntregasEnMemoria()
        val discoAlApagarse = AlmacenEnMemoria()
        var apagada = false
        lateinit var antes: CocinaDelEnsayo
        antes = CocinaDelEnsayo(config, alEsperar = {
            if (!apagada) {
                apagada = true
                tablaAlApagarse.filas.putAll(antes.tabla.filas)
                antes.almacen.leer()?.let { discoAlApagarse.escribir(it) }
            }
        })
        antes.impresoraPrendida = true
        antes.tronando = setOf("st_postres")
        antes.despacharRonda(
            tiempos.mapIndexed { i, renglones -> ComandaDispatcher.Pedido(renglones, "T${i + 1}", hoja = antes.libreta.hoja()) },
        )
        assertTrue("la caja tuvo que insistir con Postres", apagada)
        assertEquals("antes de apagarse salió UNA hoja por tiempo en Barra", tiempos.size, antes.hojas.count { it.first == "st_barra" })
        return CocinaDelEnsayo(config, tabla = tablaAlApagarse, almacen = discoAlApagarse)
    }

    @Test
    fun `P1 D7 si la caja se reinicia mientras insiste con Postres, Barra no recibe otra vez su hoja y Postres si la recibe`() {
        val despues = reinicioMientrasInsisteConPostres(listOf(cafe, pastel))
        despues.impresoraPrendida = true

        runBlocking {
            despues.ticAlReabrir()
            assertEquals(EstadoDeComanda.Salio, despues.laLibretaImprime())
            despues.tic()
        }

        assertEquals("sólo Postres, que es la que faltaba", listOf("st_postres" to false), despues.hojas)
    }

    /** El segundo tiempo también sacó lo de Barra antes de ponerse a esperar a Postres (hz:d97109a2:D6). */
    @Test
    fun `P1 D7 en una ronda de dos tiempos el reinicio no repite ninguna hoja de Barra`() {
        val despues = reinicioMientrasInsisteConPostres(listOf(cafe, pastel), listOf(cafe.copy(orderItemId = "oi_6"), pastel.copy(orderItemId = "oi_7")))
        despues.impresoraPrendida = true

        runBlocking {
            despues.ticAlReabrir()
            despues.laLibretaImprime()
            despues.tic()
        }

        assertEquals("sólo Postres, una por tiempo", listOf("st_postres" to false, "st_postres" to false), despues.hojas)
    }

    /** Barra tiene impresora Y pantalla. El reinicio deja lo mismo que terminar el despacho sin reinicio: su papel salió, y su fila espera a la pantalla. */
    @Test
    fun `P1 D7 impresora y pantalla - tras el reinicio Barra no repite su hoja`() {
        val despues = reinicioMientrasInsisteConPostres(listOf(cafePorProducto, pastel), config = barraConImpresoraYPantalla.conPostres())
        despues.impresoraPrendida = true

        runBlocking {
            despues.ticAlReabrir()
            despues.laLibretaImprime()
            despues.tic()
        }

        assertEquals("sólo Postres, que es la que faltaba", listOf("st_postres" to false), despues.hojas)
        assertEquals("como al terminar el despacho: sin papel, para su pantalla", listOf(false), despues.filasConPapel())
    }

    /** Si fue Barra la que no salió, el reinicio la sigue debiendo: cerrar antes nunca puede perder papel. */
    @Test
    fun `P1 D7 si Barra es la que truena, tras el reinicio su hoja sale`() {
        val tabla = EntregasEnMemoria()
        val disco = AlmacenEnMemoria()
        lateinit var antes: CocinaDelEnsayo
        antes = CocinaDelEnsayo(barraDePantallaYPostres, alEsperar = {
            if (tabla.filas.isEmpty()) {
                tabla.filas.putAll(antes.tabla.filas)
                antes.almacen.leer()?.let { disco.escribir(it) }
            }
        })
        antes.impresoraPrendida = true
        antes.tronando = setOf("st_barra")
        antes.despacharRonda(listOf(ComandaDispatcher.Pedido(listOf(cafe, pastel), "T1", hoja = antes.libreta.hoja())))

        val despues = CocinaDelEnsayo(barraDePantallaYPostres, tabla = tabla, almacen = disco)
        despues.impresoraPrendida = true
        runBlocking {
            despues.ticAlReabrir()
            despues.laLibretaImprime()
            despues.tic()
        }

        assertEquals("UNA hoja de respaldo de Barra", listOf("st_barra" to true), despues.hojas)
    }

    /**
     * La marca que esconde la tarjeta de la pantalla va con la hoja: si esperara a Postres, el reinicio la dejaría en papel Y en pantalla.
     * Primero se cierra la fila: si la app muere mientras la cola guarda la marca, la hoja no se repite (Codex r2 #2).
     */
    @Test
    fun `P1 D7 la marca de papel de Barra se encola antes de insistir con Postres y una sola vez`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns barraDePantallaYPostres
        val pasos = mutableListOf<String>()
        coEvery { cola.enqueue(any(), any(), any(), any(), any()) } answers {
            pasos += "marca " + thirdArg<JsonObject>()["stationId"]!!.jsonPrimitive.content
            "m-1"
        }
        coEvery { entrega.cerrar(any()) } answers { pasos += "cierra " + firstArg<List<EntregaKds>>().joinToString { it.mensaje.stationId } }
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } answers {
            val (truenan, salen) = firstArg<List<TicketPlan>>().partition { it.stationId == "st_postres" }
            if (salen.isNotEmpty()) pasos += "imprime " + salen.joinToString { it.stationId!! }
            ComandaPrinter.Result(
                attempted = truenan.size + salen.size, printed = salen.size, skippedNoPrinter = 0, lastError = "offline",
                failedStations = truenan.map { "Postres" }, failedPlans = truenan, hojas = salen.size,
            )
        }

        ComandaDispatcher(
            printConfigRepository,
            ReintentoDeComanda(comandaPrinter, esperar = { pasos += "espera" }, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
            printerService, cola, entrega,
        ).dispatch(
            venueId = "venue-1", lines = listOf(cafe, pastel), orderNumber = "1234", orderType = "En tienda",
            maxIntentos = 2, servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        )

        assertEquals(listOf("imprime st_barra", "cierra st_barra", "marca st_barra", "espera"), pasos.take(4))
        assertEquals("una sola marca", 1, pasos.count { it.startsWith("marca") })
    }

    // Codex código r1 #2, #4 y #5: mientras la libreta no imprima la hoja, la fila conserva su papel y la rescata.

    /** #2: la libreta no llegó al disco y la caja se reinicia. La tabla de entregas (Room) sí sobrevive. */
    @Test
    fun `P1 D28 si la libreta no pudo escribir y la caja se reinicia, la fila conserva su papel y sale UNA hoja`() = runTest {
        val antes = CocinaDelEnsayo(barraConImpresoraYPantalla, almacen = AlmacenEnMemoria().apply { aceptaEscrituras = false })
        antes.despachar()

        val despues = CocinaDelEnsayo(barraConImpresoraYPantalla, tabla = antes.tabla, almacen = antes.almacen.apply { aceptaEscrituras = true })
        despues.impresoraPrendida = true
        assertNull("la libreta del reinicio no tiene nada", despues.laLibretaImprime())
        despues.tic()
        despues.tic()

        assertEquals("la fila la rescata: UNA hoja, en su impresora", listOf("st_barra" to false), despues.hojas)
    }

    /** #4: la integrada se desconecta en el intento de la libreta: queda «sin impresora» y la libreta ya no tiene qué reenviar. */
    @Test
    fun `P1 D28 si la estacion se queda sin impresora y su pantalla no contesta, la libreta saca UNA hoja de RESPALDO`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.despachar()
        cocina.impresoraPrendida = true
        cocina.sinImpresora = setOf("st_barra")
        assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())

        cocina.sinImpresora = emptySet()
        cocina.laLibretaImprime()
        cocina.tic()
        cocina.tic()

        assertEquals("UNA hoja de RESPALDO, en la de la caja", listOf("st_barra" to true), cocina.hojas)
        assertEquals("la fila sigue para la pantalla, sin papel", listOf(false), cocina.filasConPapel())
    }

    /** #5: la libreta descarta la comanda por la hora: la caja la guardó con el reloj adelantado más de una hora o hace más de 8 h. */
    @Test
    fun `P1 D28 si la libreta descarta la comanda por la hora, la fila conserva su papel y sale UNA hoja`() = runTest {
        val ahora = System.currentTimeMillis()
        for (guardadaEn in listOf(ahora + 2L * 60 * 60 * 1_000, ahora - 9L * 60 * 60 * 1_000)) {
            val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
            cocina.despachar(guardadaEn = guardadaEn)
            cocina.impresoraPrendida = true
            assertNull("la libreta la descartó sin imprimirla", cocina.laLibretaImprime())
            cocina.tic()
            cocina.tic()

            assertEquals("guardada en $guardadaEn: la fila la rescata", listOf("st_barra" to false), cocina.hojas)
        }
    }

    /**
     * Codex código r1 #1: la libreta imprimió, pero la escritura que le quita el papel a la fila falla. En el mismo proceso el
     * replay no la imprime. Por la ronda de Mesas, donde el `soltar(guardadasAntes)` del final sí escribe.
     */
    @Test
    fun `P1 D28 si falla la escritura que le quita el papel a la fila despues de que la libreta imprimio, el replay no la imprime`() = runBlocking {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.tabla.fallaSoltarConTrabajo = true
        cocina.despacharRonda(listOf(ComandaDispatcher.Pedido(listOf(cafePorProducto), "Mesa 5", etiquetaPantalla = "Mesa 5", omitirSinComanda = true)))
        cocina.impresoraPrendida = true
        assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())
        cocina.tic()
        cocina.tic()

        assertEquals("una sola hoja: la de la libreta", listOf("st_barra" to false), cocina.hojas)
    }

    /** «Ya la canté» en una estación con impresora y pantalla: la cajera la cantó, así que la fila ya no imprime; la pantalla sí la recibe. */
    @Test
    fun `P1 D28 ya la cante en una estacion con impresora y pantalla - el replay no saca papel y la tarjeta llega cuando vuelve la pantalla`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.despachar()
        cocina.cantar()
        cocina.impresoraPrendida = true
        cocina.tic()
        cocina.tic()
        assertEquals("cero hojas: se cantó", emptyList<Pair<String?, Boolean>>(), cocina.hojas)
        assertEquals("la fila sigue para la pantalla, sin papel", listOf(false), cocina.filasConPapel())

        cocina.pantallaContesta = true
        cocina.tic()
        assertTrue("la tarjeta llegó a la pantalla", cocina.tabla.filas.isEmpty())
    }

    // MARK: - hz:74e85c6b:D2: papel y pantalla son dos obligaciones; la copia vive hasta que su pantalla la recibe

    private fun enMesa(vararg lineas: RoutableItem) = listOf(ComandaDispatcher.Pedido(lineas.toList(), "Mesa 5", etiquetaPantalla = "Mesa 5", omitirSinComanda = true))
    private fun EntregasEnMemoria.todasSoltadas() = filas.values.all { it.soltadaEnMillis != null }
    private val retenido = com.avoqado.pos.pos.data.model.ServiceCourseSnapshot("mains", "Principales", "STANDARD", preparationVersion = 1)

    /** El caso reportado: la impresora de Barra sacó su hoja y su pantalla estaba apagada. Antes, la copia se borraba con el papel. */
    @Test
    fun `P1 por producto la hoja que salio deja su copia sin papel, y la de un solo Listo la borra`() {
        for ((config, deRespaldo) in listOf(barraConImpresoraYPantalla to false, conBarraSoloPantalla to true)) {
            val cocina = CocinaDelEnsayo(config)
            cocina.impresoraPrendida = true
            cocina.despacharRonda(enMesa(cafePorProducto))
            assertEquals(listOf("st_barra" to deRespaldo), cocina.hojas)
            assertEquals("respaldo=$deRespaldo: sin papel, para su pantalla", listOf(false), cocina.filasConPapel())
            assertTrue(cocina.tabla.todasSoltadas())
        }
        val v0 = CocinaDelEnsayo(conBarraSoloPantalla)
        v0.impresoraPrendida = true
        v0.despacharRonda(enMesa(cafe))
        assertEquals(listOf("st_barra" to true), v0.hojas)
        assertTrue(v0.tabla.filas.isEmpty())
    }

    @Test
    fun `P1 sin ninguna impresora la copia se queda sin papel, de un solo Listo y por producto`() {
        conImpresoras()
        for (linea in listOf(cafe, cafePorProducto)) {
            val cocina = CocinaDelEnsayo(conBarraSoloPantalla)
            cocina.impresoraPrendida = true
            cocina.sinImpresora = setOf("st_barra")
            cocina.sinCaja = true
            cocina.despacharRonda(enMesa(linea))
            assertEquals(listOf(false), cocina.filasConPapel())
            assertTrue(cocina.tabla.todasSoltadas())
            cocina.sinCaja = false // ya hay en qué: una copia sin papel no se imprime tarde, sólo la espera su pantalla
            runBlocking { cocina.tic() }
            assertEquals(emptyList<Pair<String?, Boolean>>(), cocina.hojas)
            assertEquals(1, cocina.tabla.filas.size)
        }
    }

    /** Lo que espera su tiempo no lleva papel. Al salir la hoja de Barra, la copia de Postres se borraba por «ya decidida». */
    @Test
    fun `P1 lo que espera su tiempo conserva su copia aunque salga la hoja de otra estacion`() {
        every { transporteLan.pantallasDe("st_postres") } returns listOf(pantallaBarra)
        val postres = StationInfo(id = "st_postres", name = "Postres", printerId = "pr_3", active = true, hasKitchenDisplay = true)
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla.copy(
            stations = barraConImpresoraYPantalla.stations + postres,
            productOverrides = barraConImpresoraYPantalla.productOverrides + ProductOverride(productId = "prod_postre", printStationId = "st_postres"),
        ))
        cocina.impresoraPrendida = true
        cocina.despacharRonda(enMesa(cafePorProducto, pastel.copy(serviceCourse = retenido)))
        assertEquals(listOf("st_barra" to false), cocina.hojas)
        assertEquals(setOf("round:rk:st_barra|oi_2", "round:rk:st_postres|oi_5"), cocina.tabla.filas.keys.toSet())
    }

    /** Puros tiempos retenidos: no hay papel que decidir y el despacho regresaba sin soltar la copia; quedaba «en curso» hasta reiniciar. */
    @Test
    fun `P1 una venta de puros tiempos retenidos sin acuse suelta su copia`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        assertNull(cocina.despachador.dispatch(
            venueId = "venue-1", lines = listOf(cafe.copy(serviceCourse = retenido)), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1",
        ))
        assertEquals(1, cocina.tabla.filas.size)
        assertTrue(cocina.tabla.todasSoltadas())
    }

    /** Codex plan r1 #3: mientras se espera al recibo cancelan la cuenta y su copia se borra. El despacho no la vuelve a escribir. */
    @Test
    fun `P1 una copia borrada mientras se despacha no se vuelve a crear`() = runTest {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.despachador.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val recibo = kotlinx.coroutines.Job()
        val job = cocina.despachador.despacharEnFondo(
            "venue-1", "1234", enMesa(cafe.copy(serviceCourse = retenido)), servidorLaTiene = true, origenDelFolio = "round:rk", despuesDe = recibo,
        )
        assertEquals(1, cocina.tabla.filas.size)
        cocina.tabla.filas.clear()
        recibo.complete()
        job.join()
        assertTrue(cocina.tabla.filas.isEmpty())
    }

    @Test
    fun `P1 si no se pudo guardar por adelantado, el despacho la guarda`() {
        val cocina = CocinaDelEnsayo(barraConImpresoraYPantalla)
        cocina.tabla.fallanLosProximos = 1
        cocina.despacharRonda(enMesa(cafe.copy(serviceCourse = retenido)))
        assertEquals(setOf("round:rk:st_barra|oi_2"), cocina.tabla.filas.keys.toSet())
    }

    private val pastelPorProducto = RoutableItem(orderItemId = "oi_3", productId = "prod_postre", categoryId = null, productName = "Pastel",
        quantity = 1, serviceCourse = cafePorProducto.serviceCourse)

    /**
     * Codex código r2 #1: la libreta reintenta, Barra sale y Postres se SALTA (sin impresora). Barra pierde su papel, aunque
     * corran más repartos con la pantalla apagada; Postres sale de RESPALDO en la siguiente vuelta:
     * primero queda anotado que Barra ya salió, por si la app se cierra mientras espera a la otra impresora (Codex r10).
     */
    @Test
    fun `P1 D28 la libreta saca Barra y Postres sin impresora sale de RESPALDO - UNA hoja de cada una aunque corran mas repartos`() = runTest {
        every { transporteLan.pantallasDe("st_postres") } returns listOf(pantallaBarra)
        val config = barraConImpresoraYPantalla.copy(
            stations = barraConImpresoraYPantalla.stations +
                StationInfo(id = "st_postres", name = "Postres", printerId = "pr_3", active = true, hasKitchenDisplay = true),
            productOverrides = barraConImpresoraYPantalla.productOverrides + ProductOverride(productId = "prod_postre", printStationId = "st_postres"),
        )
        val cocina = CocinaDelEnsayo(config)
        cocina.despachar(listOf(cafePorProducto, pastelPorProducto))
        assertEquals(listOf(true, true), cocina.filasConPapel())

        cocina.impresoraPrendida = true
        cocina.sinImpresora = setOf("st_postres")
        cocina.laLibretaImprime()
        assertEquals("Barra ya salió y quedó anotado", listOf("st_barra" to false), cocina.hojas)
        assertEquals(listOf("st_postres"), cocina.libreta.pendientes.value.single().trabajo!!.planes.map { it.stationId })
        assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime()) // Postres, sin impresora, en la de la caja
        assertEquals("las dos filas siguen sólo para su pantalla", listOf(false, false), cocina.filasConPapel())
        repeat(3) { cocina.tic() }

        assertEquals(
            "UNA hoja de Barra (la de la libreta) y Postres rescatado UNA vez en la de la caja",
            listOf("st_barra" to false, "st_postres" to true), cocina.hojas,
        )
    }

    /**
     * Codex código r2 #2: queda pendiente una comanda de Barra y de otra estación que se llama «SIN ESTACIÓN». El gerente borra
     * Barra: al reintentar, la caja la salta y también la llama «SIN ESTACIÓN»; la otra truena. No salió NADA: ninguna fila
     * pierde su papel (contar nombres daba a Barra por impresa).
     */
    @Test
    fun `P1 D28 si se salta una estacion borrada y truena otra que se llama igual, ninguna fila pierde su papel`() = runTest {
        val sinEstacion = StationInfo(id = "st_otra", name = "SIN ESTACIÓN", printerId = "pr_3", active = true)
        val config = barraConImpresoraYPantalla.copy(
            stations = barraConImpresoraYPantalla.stations + sinEstacion,
            productOverrides = barraConImpresoraYPantalla.productOverrides + ProductOverride(productId = "prod_postre", printStationId = "st_otra"),
        )
        val cocina = CocinaDelEnsayo(config)
        cocina.despachar(listOf(cafePorProducto, pastelPorProducto))
        assertEquals("sólo Barra tiene pantalla, y su fila lleva papel", listOf(true), cocina.filasConPapel())

        every { printConfigRepository.getCurrentConfig() } returns config.copy(stations = listOf(sinEstacion)) // borraron Barra
        cocina.impresoraPrendida = true
        cocina.tronando = setOf("st_otra")
        val estado = cocina.laLibretaImprime() as EstadoDeComanda.NoSalio

        assertEquals(listOf("SIN ESTACIÓN"), estado.estaciones)
        assertEquals("no salió ninguna hoja", emptyList<Pair<String?, Boolean>>(), cocina.hojas)
        assertEquals("la fila de Barra conserva su papel", listOf(true), cocina.filasConPapel())
    }

    // MARK: - hz:nube0000:na45839e: con tiempos (v1) la marca no esconde nada, sólo le da la hora al historial: toda hoja de RESPALDO avisa

    /** Lo que la caja le avisa al SERVIDOR, en orden: folio, estación, acción y orden. */
    private fun escucharAvisos(): List<List<String>> {
        val avisos = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        coEvery { cola.enqueue(any(), any(), any(), any(), any()) } answers {
            val marca = thirdArg<JsonObject>()
            avisos += listOf("sourceKey", "stationId", "action", "label").map { marca[it]!!.jsonPrimitive.content }
            "m-1"
        }
        return avisos
    }
    private fun enPapel(folio: String) = listOf("$folio:st_barra", "st_barra", "FALLBACK_PRINTED", "1234")
    private val nadie = emptyList<List<String>>()

    private val limonadaPorProducto = limonada.copy(serviceCourse = cafePorProducto.serviceCourse)

    /** Un envío de dos tiempos con UN folio: «Inmediato» lleva papel y «Principales» espera en la pantalla. */
    private val dosTiempos = enMesa(cafePorProducto) + ComandaDispatcher.Pedido(
        listOf(limonada.copy(serviceCourse = retenido)), "Mesa 5 · Principales", curso = "Principales", etiquetaPantalla = "Mesa 5", omitirSinComanda = true,
    )

    /** Al momento: su pantalla no contesta y la hoja sale. Sin tiempos, dos en el mismo folio siguen callando (arriba, Codex 3.6 #1). */
    @Test
    fun `P1 un envio por producto avisa por cada hoja que sale en papel, de uno o dos tiempos, en mesa y en mostrador`() {
        for ((pedidos, folio, hojas) in listOf(
            Triple(dosTiempos, "round:rk", 1), Triple(dosTiempos, "sale:ext-1", 1), Triple(enMesa(cafePorProducto), "round:rk", 1),
            // Un renglón de un «Listo» (de antes de prender los tiempos) en el mismo envío: para el SERVIDOR el folio entero los lleva.
            Triple(enMesa(cafePorProducto) + enMesa(limonada), "round:rk", 2),
        )) {
            val avisos = escucharAvisos()
            val cocina = CocinaDelEnsayo(conBarraSoloPantalla)
            cocina.impresoraPrendida = true
            cocina.despacharRonda(pedidos, folio)

            assertEquals("Principales no lleva papel", List(hojas) { "st_barra" to true }, cocina.hojas)
            assertEquals(List(hojas) { enPapel(folio) }, avisos)
        }
    }

    /** Sin guardado previo no se sabe qué folios comparten los tiempos: con un solo renglón de un «Listo» en la ronda, nadie avisa. */
    @Test
    fun `P1 sin guardado previo dos tiempos avisan solo si todo es por producto`() {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        imprimeTodo(mutableListOf(), mutableListOf())
        val sinWifi = ComandaDispatcher(
            printConfigRepository,
            ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
            printerService,
            cola,
        )
        for ((pedidos, esperados) in listOf(dosTiempos to listOf(enPapel("round:rk")), enMesa(cafePorProducto) + enMesa(limonada) to nadie)) {
            val avisos = escucharAvisos()
            val ronda = sinWifi.despacharEnFondo("venue-1", "1234", pedidos, servidorLaTiene = false, origenDelFolio = "round:rk")
            runBlocking { withTimeout(5_000) { ronda.join() } }
            assertEquals(esperados, avisos)
        }
    }

    /** La impresora estaba apagada y la hoja sale después: «Volver a imprimir» y el reloj de la libreta son el mismo camino. */
    @Test
    fun `P1 la hoja que saca la libreta avisa cuando sale y no antes, y sin tiempos sigue sin avisar`() = runBlocking {
        for ((pedidos, folio, avisa) in listOf(
            Triple(dosTiempos, "round:rk", true), Triple(dosTiempos, "sale:ext-1", true),
            Triple(enMesa(cafe), "round:rk", false), Triple(enMesa(cafe), "sale:ext-1", false),
        )) {
            val avisos = escucharAvisos()
            val cocina = CocinaDelEnsayo(conBarraSoloPantalla)
            cocina.despacharRonda(pedidos, folio)
            assertTrue(cocina.laLibretaImprime() is EstadoDeComanda.NoSalio)
            assertEquals("la impresora sigue apagada", nadie, avisos)

            cocina.impresoraPrendida = true
            assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())
            repeat(2) { cocina.tic() }
            assertEquals(listOf("st_barra" to true), cocina.hojas)
            assertEquals(if (avisa) listOf(enPapel(folio)) else nadie, avisos)
        }
    }

    /** Dos rondas de la misma mesa comparten orden y estación: cada hoja avisa sólo el folio de SU fila. */
    @Test
    fun `P1 dos rondas en la libreta avisan cada una con su folio`() = runBlocking {
        val avisos = escucharAvisos()
        val cocina = CocinaDelEnsayo(conBarraSoloPantalla)
        cocina.despacharRonda(enMesa(cafePorProducto), "round:r1")
        cocina.despacharRonda(enMesa(limonadaPorProducto), "round:r2")
        cocina.impresoraPrendida = true
        for ((producto, avisados) in listOf("Limonada" to listOf("round:r2"), "Café" to listOf("round:r2", "round:r1"))) {
            val debe = cocina.libreta.pendientes.value.mapNotNull { it.trabajo }.single { it.planes.single().lines.single().productName == producto }
            assertEquals(EstadoDeComanda.Salio, cocina.despachador.reintentar(debe, refrescar = false, seDebia = true))
            assertEquals(avisados.map(::enPapel), avisos)
        }
    }

    /** La app murió con la hoja sin salir y la libreta vacía: la saca el replay, que por dentro reintenta por el mismo camino. */
    @Test
    fun `P1 la hoja que saca el replay tras reiniciar avisa una sola vez, tambien la de una ronda, y sin tiempos como siempre`() = runBlocking {
        for ((pedidos, folio, avisa) in listOf(
            Triple(dosTiempos, "round:rk", true), Triple(dosTiempos, "sale:ext-1", true),
            Triple(enMesa(cafe), "round:rk", false), Triple(enMesa(cafe), "sale:ext-1", true),
        )) {
            val antes = CocinaDelEnsayo(conBarraSoloPantalla)
            antes.despacharRonda(pedidos, folio)
            val avisos = escucharAvisos()
            val despues = CocinaDelEnsayo(conBarraSoloPantalla, tabla = antes.tabla)
            despues.impresoraPrendida = true
            repeat(2) { despues.ticAlReabrir() }

            assertEquals(listOf("st_barra" to true), despues.hojas)
            assertEquals("$folio por producto=${pedidos === dosTiempos}", if (avisa) listOf(enPapel(folio)) else nadie, avisos)
        }
    }

    @Test
    fun `P1 lo que se canto, lo que ya tiene su pantalla y lo que se cancelo completo no avisan`() = runBlocking {
        val avisos = escucharAvisos()
        val conLlave = cafePorProducto.copy(externalId = "sync:rk:0")
        suspend fun sinHoja(que: String, resolver: suspend CocinaDelEnsayo.() -> Unit) {
            val cocina = CocinaDelEnsayo(conBarraSoloPantalla)
            cocina.despacharRonda(enMesa(conLlave))
            cocina.resolver()
            repeat(2) { cocina.tic() }
            assertEquals(que, emptyList<Pair<String?, Boolean>>(), cocina.hojas)
            assertEquals(que, nadie, avisos)
        }
        sinHoja("«Ya la canté»") { cantar(); impresoraPrendida = true }
        sinHoja("su pantalla") { pantallaContesta = true; tic(); impresoraPrendida = true; assertEquals(EstadoDeComanda.Salio, laLibretaImprime()) }
        sinHoja("cancelada") {
            impresoraPrendida = true
            val debe = libreta.pendientes.value.single().trabajo!!
            assertEquals(EstadoDeComanda.Salio, despachador.reintentar(debe, refrescar = false, seDebia = true, canceladas = setOf("sync:rk:0")))
            libreta.limpiar()
        }
    }

    /** Su hoja sale siempre, conteste o no la pantalla: no es de RESPALDO. */
    @Test
    fun `P1 la hoja que sale en la impresora de su estacion no avisa, la saque la libreta o el replay`() = runBlocking {
        val avisos = escucharAvisos()
        for (folio in listOf("round:rk", "sale:ext-1")) for (reinicia in listOf(false, true)) for (enSuPantalla in listOf(false, true)) {
            val caso = "$folio reinicia=$reinicia enSuPantalla=$enSuPantalla"
            val antes = CocinaDelEnsayo(barraConImpresoraYPantalla)
            antes.despacharRonda(dosTiempos, folio)
            antes.pantallaContesta = enSuPantalla
            antes.tic() // la libreta la tiene: el replay espera
            val cocina = if (reinicia) CocinaDelEnsayo(barraConImpresoraYPantalla, tabla = antes.tabla) else antes
            cocina.impresoraPrendida = true
            cocina.laLibretaImprime()
            repeat(2) { cocina.ticAlReabrir() }

            assertEquals(caso, listOf("st_barra" to false), cocina.hojas)
            assertEquals(caso, nadie, avisos)
        }
    }

    /** El aviso nunca estorba al papel: si la cola no lo guarda, la hoja cuenta como salida y nadie la repite. */
    @Test
    fun `P1 si el aviso no se puede guardar la hoja no se repite`() = runBlocking {
        var intentos = 0
        coEvery { cola.enqueue(any(), any(), any(), any(), any()) } answers { intentos++; throw IllegalStateException("disco lleno") }
        val cocina = CocinaDelEnsayo(conBarraSoloPantalla)
        cocina.despacharRonda(dosTiempos)
        cocina.impresoraPrendida = true
        assertEquals(EstadoDeComanda.Salio, cocina.laLibretaImprime())
        repeat(2) { cocina.tic() }
        assertEquals("se intentó avisar", 1, intentos)
        assertEquals(listOf("st_barra" to true), cocina.hojas)
    }

    // MARK: - «No lleva comanda» (10-nov-2026): las ventas del POS no mandan ni avisan lo de una estación sin comanda

    private val tiendaSinComanda = StationInfo(id = "st_tienda", name = "Tienda", printerId = null, active = true, sendsComanda = false)
    private val conTienda = PrintConfig(
        stations = listOf(StationInfo(id = "st_barra", name = "Barra", printerId = "pr_1", active = true), tiendaSinComanda),
        productOverrides = listOf(
            ProductOverride(productId = "prod_takis", printStationId = "st_tienda"),
            ProductOverride(productId = "prod_cafe", printStationId = "st_barra"),
        ),
    )
    private val takis = RoutableItem(orderItemId = "oi_t", productId = "prod_takis", categoryId = null, productName = "Takis", quantity = 1)

    @Test
    fun solo_tienda_devuelve_SinComanda_sin_libreta() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conTienda
        val reporte = mockk<ReporteDeComandas>(relaxed = true)
        val despachador = ComandaDispatcher(printConfigRepository, ReintentoDeComanda(comandaPrinter, reporteDeComandas = reporte), printerService, cola, entrega)
        val estados = mutableListOf<EstadoDeComanda>()

        val estado = despachador.dispatch(
            venueId = "venue-1", lines = listOf(takis), orderNumber = "1234", orderType = "En tienda",
            servidorLaTiene = true, origenDelFolio = "sale:ext-1", alCambiarEstado = { estados += it },
            omitirSinComanda = true,
        )

        assertEquals(EstadoDeComanda.SinComanda, estado)
        assertEquals(listOf<EstadoDeComanda>(EstadoDeComanda.SinComanda), estados)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { reporte.reportar(any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { entrega.guardar(any(), any()) }
        coVerify(exactly = 0) { entrega.entregar(any(), any()) }
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }

        // La ronda de mesa / el mostrador por tiempos: el mismo filtro viaja en cada `Pedido`.
        val enFondo = java.util.concurrent.CopyOnWriteArrayList<EstadoDeComanda>()
        despachador.despacharEnFondo(
            venueId = "venue-1", orderNumber = "1234",
            pedidos = listOf(ComandaDispatcher.Pedido(listOf(takis), "Mesa 5", omitirSinComanda = true)),
            alCambiarEstado = { enFondo += it },
        ).join()
        assertEquals(listOf<EstadoDeComanda>(EstadoDeComanda.SinComanda), enFondo.toList())
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
    }

    /** Review Focus 1: café + Takis — sale el café en Barra; si Barra truena, el aviso habla SÓLO de Barra. */
    @Test
    fun mezcla_avisa_solo_lo_que_fallo() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conTienda
        val planes = mutableListOf<List<TicketPlan>>()
        coEvery { comandaPrinter.printComandas(capture(planes), any(), any(), any(), any()) } answers {
            ComandaPrinter.Result(attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "printer offline",
                failedStations = listOf("Barra"), failedPlans = firstArg())
        }

        val estado = dispatcher.dispatch(
            venueId = "venue-1", lines = listOf(cafe, takis), orderNumber = "1234", orderType = "En tienda",
            maxIntentos = 1, omitirSinComanda = true,
        )

        assertEquals(listOf(listOf("st_barra")), planes.map { p -> p.map { it.stationId } })
        assertEquals(listOf("Barra"), (estado as EstadoDeComanda.NoSalio).estaciones)
        assertEquals(listOf("st_barra"), estado.trabajo!!.planes.map { it.stationId })
    }

    /** Uber/Rappi, pedidos en línea y el KDS llaman sin el filtro: la estación sin comanda se rutea EXACTAMENTE como hoy. */
    @Test
    fun fuera_del_pos_no_cambia() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conTienda
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())

        val estado = dispatcher.dispatch(venueId = "venue-1", lines = listOf(cafe, takis), orderNumber = "1234", orderType = "Uber Eats")
        dispatcher.dispatchAreaComanda(
            venueId = "venue-1", lines = listOf(takis), areaTicketCode = "9470000015", areaName = "Tienda",
            mode = FulfillmentMode.IMMEDIATE, moment = ComandaMoment.AREA_TICKET_ISSUED,
        )

        assertEquals(EstadoDeComanda.Salio, estado)
        assertEquals(listOf(listOf("st_barra", "st_tienda"), listOf("st_tienda")), planes.map { p -> p.map { it.stationId } })
    }

    // MARK: - Reparto (Task 7): estación fija, «Sin comanda» sin callar y configFija

    private val conCocinaYBarra = PrintConfig(
        stations = listOf(
            StationInfo(id = "cocina", name = "Cocina", printerId = "pr_1", active = true),
            StationInfo(id = "barra", name = "Barra", printerId = "pr_2", active = true),
            StationInfo(id = "apagada", name = "Apagada", printerId = "pr_3", active = false),
        ),
        productOverrides = listOf(
            ProductOverride(productId = "prod_taco", printStationId = "cocina"),
            ProductOverride(productId = "prod_cafe", printStationId = "barra"),
        ),
        defaultStationId = "cocina",
    )
    private val tacoCocina = RoutableItem(orderItemId = "oi_a", productId = "prod_taco", categoryId = null, productName = "Taco", quantity = 1)

    private suspend fun planesDe(estacionFija: String?): List<List<String>> {
        every { printConfigRepository.getCurrentConfig() } returns conCocinaYBarra
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())
        dispatcher.dispatch(
            venueId = "venue-1", lines = listOf(tacoCocina, cafe), orderNumber = "1", orderType = "Delivery",
            estacionFija = estacionFija,
        )
        return planes.single().map { p -> listOf(p.stationId ?: "?") + p.lines.map { it.productName } }
    }

    @Test
    fun `estacionFija junta todos los renglones en UN plan de esa estacion`() = runTest {
        assertEquals(listOf(listOf("barra", "Taco", "Café")), planesDe("barra"))
    }

    @Test
    fun `estacionFija inexistente o inactiva rutea como hoy`() = runTest {
        val comoHoy = planesDe(null)
        assertEquals(2, comoHoy.size)
        assertEquals(comoHoy, planesDe("inexistente"))
        assertEquals(comoHoy, planesDe("apagada"))
    }

    @Test
    fun `callarSinCocina false no calla el fallo del negocio sin cocina y el default si`() = runTest {
        val sinCocina = PrintConfig(stations = listOf(tiendaSinComanda, StationInfo(id = "st_off", name = "Off", printerId = null, active = false)))
        every { printConfigRepository.getCurrentConfig() } returns sinCocina
        every { printerService.savedPrinters } returns MutableStateFlow(emptyList())
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), copiasPendientes = any()) } returns
            ComandaPrinter.Result(attempted = 0, printed = 0, skippedNoPrinter = 1, lastError = null, skippedStations = listOf("SIN ESTACIÓN"))
        suspend fun estado(callar: Boolean?) = (
            if (callar == null) {
                dispatcher.dispatch(venueId = "venue-1", lines = listOf(cafe), orderNumber = "1", orderType = "Delivery", maxIntentos = 1, omitirSinComanda = true)
            } else {
                dispatcher.dispatch(venueId = "venue-1", lines = listOf(cafe), orderNumber = "1", orderType = "Delivery", maxIntentos = 1, omitirSinComanda = true, callarSinCocina = callar)
            }
            ) as EstadoDeComanda.NoSalio

        assertTrue("default: se calla como hoy", estado(null).sinImpresoraDeCocina)
        assertFalse("callarSinCocina=false: no se calla", estado(false).sinImpresoraDeCocina)
    }

    @Test
    fun `reintentar con configFija imprime con la config de A y sin ella con la vigente B`() = runTest {
        val a = PrintConfig(stations = listOf(StationInfo(id = "st_a", name = "A", printerId = "pr_a", active = true)))
        val b = PrintConfig(stations = listOf(StationInfo(id = "st_b", name = "B", printerId = "pr_b", active = true)))
        every { printConfigRepository.getCurrentConfig() } returns b
        val configs = mutableListOf<PrintConfig>()
        imprimeTodo(mutableListOf(), configs)
        val trabajo = TrabajoPendiente(
            planes = listOf(TicketPlan("st_a", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))),
            config = a, orderNumber = "1", orderType = "Delivery", serverName = null, comboNames = emptyMap(),
            venueId = null, orderId = null,
        )

        dispatcher.reintentar(trabajo, configFija = a)
        dispatcher.reintentar(trabajo)

        assertEquals(listOf("st_a"), configs[0].stations.map { it.id })
        assertEquals(listOf("st_b"), configs[1].stations.map { it.id })
    }

    @Test
    fun `estacionFija conserva el orden del carrito`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conCocinaYBarra
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())
        val agua = RoutableItem(orderItemId = "oi_w", productId = "prod_agua", categoryId = null, productName = "Agua", quantity = 1)
        val conAgua = conCocinaYBarra.copy(productOverrides = conCocinaYBarra.productOverrides + ProductOverride(productId = "prod_agua", printStationId = "cocina"))
        every { printConfigRepository.getCurrentConfig() } returns conAgua

        dispatcher.dispatch(venueId = "venue-1", lines = listOf(tacoCocina, cafe, agua), orderNumber = "1", orderType = "Delivery", estacionFija = "barra")

        assertEquals(listOf("Taco", "Café", "Agua"), planes.single().single().lines.map { it.productName })
    }

    @Test
    fun `estacionFija de una estacion Sin comanda se ignora`() = runTest {
        val config = conCocinaYBarra.copy(stations = conCocinaYBarra.stations + tiendaSinComanda)
        every { printConfigRepository.getCurrentConfig() } returns config
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())

        dispatcher.dispatch(venueId = "venue-1", lines = listOf(tacoCocina, cafe), orderNumber = "1", orderType = "Delivery", estacionFija = "st_tienda")

        assertEquals(2, planes.single().size)
    }

    @Test
    fun `el plan fusionado que absorbe un renglon sin estacion queda unrouted false`() = runTest {
        val config = PrintConfig(stations = listOf(StationInfo(id = "barra", name = "Barra", printerId = "pr_2", active = true)))
        every { printConfigRepository.getCurrentConfig() } returns config
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())

        dispatcher.dispatch(venueId = "venue-1", lines = listOf(tacoCocina), orderNumber = "1", orderType = "Delivery", estacionFija = "barra")

        val plan = planes.single().single()
        assertEquals("barra", plan.stationId)
        assertFalse(plan.unrouted)
    }

    @Test
    fun `la validacion de estacionFija usa configDeLaRonda y no el repositorio`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns sinEstaciones
        val planes = mutableListOf<List<TicketPlan>>()
        imprimeTodo(planes, mutableListOf())

        dispatcher.dispatch(
            venueId = "venue-1", lines = listOf(tacoCocina, cafe), orderNumber = "1", orderType = "Delivery",
            configDeLaRonda = conCocinaYBarra, estacionFija = "barra",
        )

        assertEquals(listOf("barra"), planes.single().map { it.stationId })
    }

    @Test
    fun `estacionFija con todo Sin comanda y omitirSinComanda devuelve SinComanda sin imprimir`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conTienda
        val estado = dispatcher.dispatch(
            venueId = "venue-1", lines = listOf(takis), orderNumber = "1", orderType = "Delivery",
            omitirSinComanda = true, estacionFija = "st_barra",
        )

        assertEquals(EstadoDeComanda.SinComanda, estado)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
    }

    // MARK: - hz:ffa5d034:D2: la hoja vive en disco desde antes de imprimirse

    private class DiscoDePrueba : AlmacenDeTexto {
        @Volatile var texto: String? = null
        override fun leer() = texto
        override fun escribir(texto: String): Boolean { this.texto = texto; return true }
        override fun borrar() { texto = null }
    }

    /** Lo que encuentra la app al reabrirse con este disco. */
    private fun DiscoDePrueba.alReabrir() = ComandasPendientesStore(this).also { it.cargar("venue-1") }.pendientes.value.map { it.trabajo!! }

    private fun dosTiempos(store: ComandasPendientesStore) = listOf("Mesa 8 · Entradas", "Mesa 8 · Postres").mapIndexed { i, t ->
        ComandaDispatcher.Pedido(lines = listOf(taco.copy(orderItemId = "oi_$i")), orderType = t, hoja = store.hoja())
    }

    /** El proceso muere con el primer tiempo en la impresora: al reabrir siguen los DOS, y dicen que van tarde. */
    @Test
    fun `P1 las hojas de todos los tiempos estan en disco antes del primer intento`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        dispatcher.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { awaitCancellation() }
        val disco = DiscoDePrueba()

        val job = dispatcher.despacharEnFondo("venue-1", "ORD-1", dosTiempos(ComandasPendientesStore(disco)))

        val quedan = disco.alReabrir()
        assertEquals(listOf("Mesa 8 · Entradas", "Mesa 8 · Postres"), quedan.map { it.orderType })
        assertTrue(quedan.all { it.encabezado.orEmpty().single().contains("ATRASADA · se pidió a las ") })
        job.cancel()
    }

    /** Todo salió: no queda nada que el reloj vuelva a mandar. */
    @Test
    fun `P1 al salir la ronda su hoja se suelta`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        dispatcher.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        val disco = DiscoDePrueba()

        dispatcher.despacharEnFondo("venue-1", "ORD-1", dosTiempos(ComandasPendientesStore(disco))).join()

        assertEquals(emptyList<TrabajoPendiente>(), disco.alReabrir())
    }

    /**
     * Codex r2 #4 y #7: el gerente movió el producto a otra estación y la caja lo sabe al refrescar. La venta queda apuntada en UN solo
     * destino, el que se va a imprimir; apartarla antes con la config vieja dejaba dos hojas, y «Ya la canté» sólo cerraba una.
     */
    @Test
    fun `P1 la hoja se apunta una sola vez, con el destino que se va a imprimir`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        coEvery { printConfigRepository.refreshConTope(any(), any()) } coAnswers {
            every { printConfigRepository.getCurrentConfig() } returns PrintConfig(
                stations = listOf(StationInfo(id = "st_barra", name = "Barra", printerId = "pr_2")), defaultStationId = "st_barra",
            )
        }
        dispatcher.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { awaitCancellation() }
        val disco = DiscoDePrueba()

        val job = dispatcher.despacharEnFondo("venue-1", "ORD-1", dosTiempos(ComandasPendientesStore(disco)).take(1))

        assertEquals(listOf("st_barra"), disco.alReabrir().single().planes.map { it.stationId })
        job.cancel()
    }

    /** Una tienda sin cocina no debe comandas: ni un instante en la libreta, o al reabrir vería «No salió la comanda». */
    @Test
    fun `P1 un negocio sin impresora de cocina no guarda ninguna hoja`() = runTest {
        conImpresoras()
        dispatcher.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val store = mockk<AlmacenDeTexto>(relaxed = true) { every { leer() } returns null }

        dispatcher.despacharEnFondo(
            "venue-1", "ORD-1",
            listOf(ComandaDispatcher.Pedido(listOf(taco), "En tienda", hoja = ComandasPendientesStore(store).hoja(), sinEstaciones = ticketLegado, omitirSinComanda = true)),
        ).join()

        io.mockk.verify(exactly = 0) { store.escribir(match { it != "[]" }) }
    }

    /** Lo que tronó a media hoja (una excepción, no una impresora apagada) se queda entero en la libreta, y el aviso ya lo sabe. */
    @Test
    fun `P1 si el despacho revienta la hoja completa sigue pendiente`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        dispatcher.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws IllegalStateException("bind")
        val disco = DiscoDePrueba()
        val avisos = mutableListOf<EstadoDeComanda>()

        dispatcher.despacharEnFondo("venue-1", "ORD-1", dosTiempos(ComandasPendientesStore(disco)).take(1), alCambiarEstado = { avisos += it }).join()

        assertEquals(listOf("st_cocina"), disco.alReabrir().single().planes.map { it.stationId })
        assertEquals(disco.alReabrir().single(), (avisos.single() as EstadoDeComanda.NoSalio).trabajo)
    }

    /** Una venta de «Cobrar» que espera a que salga el recibo antes de mandar su comanda. */
    private suspend fun kotlinx.coroutines.test.TestScope.cobrarYMientrasSaleElRecibo(
        disco: DiscoDePrueba,
        avisos: MutableList<EstadoDeComanda> = mutableListOf(),
        pasa: () -> Unit,
    ) {
        dispatcher.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val recibo = kotlinx.coroutines.Job()
        val job = dispatcher.despacharEnFondo(
            "venue-1", "ORD-1",
            listOf(ComandaDispatcher.Pedido(listOf(taco), "En tienda", hoja = ComandasPendientesStore(disco).hoja(), sinEstaciones = ticketLegado, omitirSinComanda = true)),
            despuesDe = recibo, alCambiarEstado = { avisos += it },
        )
        pasa()
        recibo.complete()
        job.join()
    }

    /** Codex r3 #1: quitan la única impresora de cocina mientras sale el recibo. La hoja se sigue debiendo y se avisa: no es una tienda. */
    @Test
    fun `P1 quitar la unica impresora mientras sale el recibo no borra la hoja`() = runTest {
        val disco = DiscoDePrueba()
        val avisos = mutableListOf<EstadoDeComanda>()

        cobrarYMientrasSaleElRecibo(disco, avisos) { conImpresoras() }

        assertEquals(listOf("impresora:k1"), disco.alReabrir().single().planes.map { it.stationId })
        assertEquals(false, (avisos.last() as EstadoDeComanda.NoSalio).sinImpresoraDeCocina)
    }

    /**
     * Codex r2 a r5: lo que se debe se decide y se guarda UNA vez, antes del recibo. Un cambio de estaciones que llega mientras sale cuenta
     * como uno que llegó después de la venta: ni otra hoja ni otro destino.
     */
    @Test
    fun `P1 un cambio de estaciones mientras sale el recibo no cambia ni repite la hoja`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        val disco = DiscoDePrueba()
        val impresos = mutableListOf<String?>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            impresos += firstArg<List<TicketPlan>>().map { it.stationId }
            assertEquals(listOf("st_cocina"), disco.alReabrir().single().planes.map { it.stationId })
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        }

        cobrarYMientrasSaleElRecibo(disco) {
            assertEquals(listOf("st_cocina"), disco.alReabrir().single().planes.map { it.stationId })
            every { printConfigRepository.getCurrentConfig() } returns PrintConfig(
                stations = listOf(StationInfo(id = "st_nueva", name = "Barra", printerId = "pr_9")), defaultStationId = "st_nueva",
            )
        }

        assertEquals(listOf<String?>("st_cocina"), impresos)
        assertEquals(emptyList<TrabajoPendiente>(), disco.alReabrir())
    }

    /** Codex r5 #3: lo de una estación «sólo pantalla» también queda en disco antes del recibo: si la app se cierra, lo rescata su fila. */
    @Test
    fun `P1 mientras sale el recibo la entrega a la pantalla ya esta guardada`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conBarraSoloPantalla
        imprimeTodo(mutableListOf(), mutableListOf())
        val tabla = EntregasEnMemoria()
        val cliente = mockk<ClienteDeComandas> { coEvery { entregar(pantallaBarra, any(), any()) } returns true }
        val despachador = despachadorConWifi(EntregaPorWifi(transporteLan, tabla, cliente))
        despachador.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val recibo = kotlinx.coroutines.Job()

        val job = despachador.despacharEnFondo(
            "venue-1", "1234", listOf(ComandaDispatcher.Pedido(listOf(cafe), "En tienda")),
            servidorLaTiene = false, origenDelFolio = "sale:ext-1", despuesDe = recibo,
        )
        assertEquals(setOf("sale:ext-1:st_barra|oi_2"), tabla.filas.keys.toSet())
        coVerify(exactly = 0) { cliente.entregar(any(), any(), any()) }
        recibo.complete()
        job.join()

        assertTrue(tabla.filas.isEmpty())
    }

    // MARK: - hz:15ec4b14:D25: «CAMBIÓ LA NOTA» sale en orden

    private val turnoDeLaNota = TrabajoPendiente.llavesDeMarcha(CAMBIO_LA_NOTA, listOf("nota:o1"))

    private fun ComandasPendientesStore.despacharNota(dice: String): kotlinx.coroutines.Job {
        val hoja = hoja(marcha = CAMBIO_LA_NOTA, enTurno = turnoDeLaNota)
        return dispatcher.despacharEnFondo("venue-1", "ORD-1", listOf(ComandaDispatcher.Pedido(
            lines = listOf(taco.copy(orderItemId = "nota:o1", productName = dice)), orderType = "Mesa 8 · $CAMBIO_LA_NOTA", hoja = hoja,
        ))).also { it.invokeOnCompletion { hoja.soltarTurno() } }
    }

    /** Codex r2: la hoja vieja podía salir DESPUÉS de la nueva. La que se está imprimiendo termina, la de en medio ya no sale y la última es la vigente. */
    @Test
    fun `P1 la ultima nota que lee la cocina es la vigente`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        dispatcher.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val salieron = mutableListOf<String>()
        val primera = CompletableDeferred<Unit>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            salieron += firstArg<List<TicketPlan>>().single().lines.single().productName
            if (salieron.size == 1) primera.await()
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        }
        val disco = DiscoDePrueba()
        val store = ComandasPendientesStore(disco)

        val hojas = listOf("sin nuez", "sin gluten", "sin leche").map { store.despacharNota(it) }
        kotlinx.coroutines.delay(2_000)
        assertEquals("esperan a la que se está imprimiendo", listOf("sin nuez"), salieron)
        assertEquals("si la app muere aquí, sale la vigente", listOf("sin leche"), disco.alReabrir().map { it.planes.single().lines.single().productName })
        primera.complete(Unit)
        hojas.forEach { it.join() }

        assertEquals(listOf("sin nuez", "sin leche"), salieron)
        assertEquals(emptyList<TrabajoPendiente>(), disco.alReabrir())
    }

    /** El reloj ya está insistiendo con la hoja de antes: la de ahora espera a que la suelte. */
    @Test
    fun `P1 la nota espera al reloj que esta imprimiendo la anterior`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        dispatcher.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val planes = mutableListOf<List<TicketPlan>>()
        coEvery { comandaPrinter.printComandas(capture(planes), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        val store = ComandasPendientesStore(DiscoDePrueba())
        val reloj = store.tomarMarcha(turnoDeLaNota)!!

        val hoja = store.despacharNota("sin leche")
        kotlinx.coroutines.delay(2_000)
        assertEquals(0, planes.size)
        store.soltarMarcha(reloj)
        hoja.join()

        assertEquals(1, planes.size)
        assertNotNull("al terminar suelta el turno", store.tomarMarcha(turnoDeLaNota))
    }

    /** Codex r3 #4: la copia de su sucursal no se deja leer y la caja ya cambió a otra: nunca sale por las estaciones de la otra. */
    @Test
    fun `P1 sin poder leer la config de su sucursal usa la que tenia al mandar, no la de otra`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns conEstaciones
        coEvery { printConfigRepository.savedConfig(any()) } throws IllegalStateException("caché ilegible")
        coEvery { printConfigRepository.refreshConTope(any(), any()) } coAnswers {
            every { printConfigRepository.getCurrentConfig() } returns PrintConfig(
                stations = listOf(StationInfo(id = "st_de_otra", name = "Barra", printerId = "pr_9")), defaultStationId = "st_de_otra",
            )
        }
        dispatcher.fondo = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val planes = slot<List<TicketPlan>>()
        coEvery { comandaPrinter.printComandas(capture(planes), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        dispatcher.despacharEnFondo("venue-1", "ORD-1", dosTiempos(ComandasPendientesStore(DiscoDePrueba())).take(1)).join()

        assertEquals("st_cocina", planes.captured.single().stationId)
    }
}
