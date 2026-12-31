package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import kotlinx.serialization.decodeFromString
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.printing.data.AlmacenDeTexto
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.printing.routing.CategoryRoute
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrinterInfo
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailModifier
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * "Volver a imprimir pedido" (Acciones) — la ÚNICA pantalla que mira el
 * [ComandaPrinter.Result], y hasta ahora la única sin una sola prueba.
 *
 * 🔴 El bug que justifica este archivo (medido en una T3 el 2026-08-09):
 * `printComandas` devolvía Unit y se tragaba cada excepción en un log, así que
 * la reimpresión cantaba "Comandas reimpresas" **aunque no saliera ni un
 * papel** — 10 s de timeout contra una impresora inalcanzable y aun así
 * palomita verde. El mesero se iba a cocina a buscar una comanda que no
 * existía, y de paso le echaba la culpa a la cocina.
 *
 * La invariante que fijan estos tests: **el aviso tiene que corresponder al
 * papel que salió.** Nada impreso = error; impreso a medias = error explícito
 * con la cuenta exacta; todo impreso = éxito. Y el motivo se dice en palabras
 * de mesero (qué revisar), nunca con el error crudo del socket.
 *
 * A diferencia del disparo automático post-envío —donde una impresora caída
 * JAMÁS puede frenar una venta y por eso el Result se ignora a propósito—,
 * aquí la acción es MANUAL: el mesero la pidió y está esperando el papel.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TableOrderReprintComandasTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val subjects = mutableListOf<TableOrderViewModel>()

    @After
    fun closeSubjects() {
        subjects.forEach { it.viewModelScope.cancel() }
        subjects.clear()
        carpetas.forEach { it.deleteRecursively() }
    }

    private val carpetas = mutableListOf<java.io.File>()
    private fun borradoresNuevos() =
        TableRoundDraftStore(java.nio.file.Files.createTempDirectory("marchar-sin-red").toFile().also { carpetas += it })

    // MARK: - Fixtures

    private val impresoraCocina = SavedPrinter(
        id = "pr1",
        name = "Cocina",
        connectionType = "wifi",
        address = "192.168.1.50",
        port = 9100,
        roles = listOf(PrinterRole.KITCHEN.value),
    )

    /** Venue configurado: una estación activa con su impresora. */
    private val configConEstacion = PrintConfig(
        printers = listOf(
            PrinterInfo(id = "pr1", name = "Cocina", connectionType = "NETWORK", address = "192.168.1.50:9100"),
        ),
        stations = listOf(StationInfo(id = "st1", name = "Cocina", printerId = "pr1", active = true)),
        defaultStationId = "st1",
    )

    private fun linea(id: String, nombre: String, course: String? = null) = OrderDetailItem(
        id = id,
        productId = "prod-$id",
        productName = nombre,
        quantity = 1,
        course = course,
    )

    private fun ok(attempted: Int, printed: Int) =
        ComandaPrinter.Result(attempted = attempted, printed = printed, skippedNoPrinter = 0, lastError = null)

    /** El error REAL que devolvió la T3: crudo, en inglés y con puertos. */
    private val errorRealDeLaT3 =
        "failed to connect to /10.0.2.2 (port 9100) from /192.168.100.217 (port 50942) after 10000ms"

    private val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
    private val printerService = mockk<PrinterService>(relaxed = true)
    private val printConfigRepository = mockk<PrintConfigRepository>(relaxed = true)
    private val tableSession = TableSession()
    private var sucursal: String? = "venue-1"

    /** Lo que espera el reintento de una comanda entre intentos; una prueba puede detenerlo aquí. */
    private var esperaDelReintento: suspend () -> Unit = {}

    private fun despachadorReal() = ComandaDispatcher(
        printConfigRepository,
        ReintentoDeComanda(comandaPrinter, esperar = { esperaDelReintento() }, reporteDeComandas = mockk(relaxed = true)),
        printerService,
    )

    /** La libreta REAL, sobre un texto en memoria. */
    private fun libreta(disco: AlmacenDeTexto = discoEnMemoria()) = ComandasPendientesStore(disco).also { it.cargar("venue-1") }

    private fun discoEnMemoria() = object : AlmacenDeTexto {
        @Volatile var texto: String? = null
        override fun leer() = texto
        override fun escribir(texto: String): Boolean { this.texto = texto; return true }
        override fun borrar() { texto = null }
    }

    /** Marchar corre en el ámbito del despachador (otro hilo): se espera su aviso en vez de leerlo al instante. */
    private fun esperarAviso(vm: TableOrderViewModel, texto: String) {
        val limite = System.currentTimeMillis() + 5_000
        while (vm.actionMessage.value != texto && System.currentTimeMillis() < limite) Thread.sleep(5)
        assertEquals(texto, vm.actionMessage.value)
    }

    /**
     * Arma el ViewModel con una mesa abierta y su cheque ya cargado — que es el
     * único estado desde el que "Volver a imprimir pedido" es alcanzable.
     */
    private fun buildVm(
        items: List<OrderDetailItem> = listOf(linea("i1", "Taco")),
        config: PrintConfig = configConEstacion,
        defaultKitchenPrinter: SavedPrinter? = impresoraCocina,
        initialTotalCents: Int = 12000,
        order: OrderDetail? = null,
        readOrder: (suspend () -> Result<OrderDetail>)? = null,
        catalogo: List<Product> = emptyList(),
        comandasPendientes: ComandasPendientesStore = libreta(),
        despachador: ComandaDispatcher = despachadorReal(),
        /** Rondas «Por sincronizar» de esta cuenta (llave → renglones), ya en el disco del aparato. */
        rondas: Map<String, List<PendingLine>> = emptyMap(),
        estadoDeRondas: String = "PENDING",
        provisional: Boolean = false,
        borradores: TableRoundDraftStore? = rondas.takeIf { it.isNotEmpty() }?.let { borradoresNuevos() },
    ): TableOrderViewModel {
        val productsRepository = mockk<ProductsRepository>(relaxed = true)
        every { productsRepository.products } returns MutableStateFlow(catalogo)
        every { productsRepository.getProduct(any()) } answers { catalogo.firstOrNull { it.id == firstArg<String>() } }
        val repository = mockk<TableServiceRepository>(relaxed = true)
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        coEvery { repository.getOrderDetail(any(), any()) } coAnswers {
            readOrder?.invoke() ?: Result.success(order ?: OrderDetail(id = "o1", orderNumber = "ORD-1", items = items))
        }

        val secureStorage = mockk<SecureStorage>(relaxed = true)
        every { secureStorage.venueId } answers { sucursal }

        val syncOutbox = mockk<SyncOutbox>(relaxed = true)
        every { syncOutbox.acks } returns MutableSharedFlow()
        every { syncOutbox.pendingCount } returns MutableStateFlow(0)
        coEvery { syncOutbox.tiposElegidos(any(), any()) } returns emptyList()
        every { syncOutbox.observarEstado(any()) } returns flowOf(estadoDeRondas)
        val orden = if (provisional) "local-1" else "o1"
        if (rondas.isNotEmpty()) borradores!!.save("venue-1", orden, emptyList(), rondas)

        val connectivityMonitor = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivityMonitor.isConnected } returns MutableStateFlow(true)

        coEvery { printConfigRepository.refresh(any()) } returns Unit
        every { printConfigRepository.getCurrentConfig() } returns config
        coEvery { printConfigRepository.savedConfig("venue-1") } returns config
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns defaultKitchenPrinter
        every { printerService.savedPrinters } returns MutableStateFlow(listOfNotNull(defaultKitchenPrinter))

        tableSession.start(
            TableSession.Active(
                tableId = "t1",
                tableNumber = "5",
                areaName = null,
                orderId = orden,
                orderNumber = if (provisional) "LOCAL-001" else "ORD-1",
                version = 1,
                totalCents = initialTotalCents,
                mode = TableSession.Mode.ORDERING,
                isProvisional = provisional,
                localOrderId = orden.takeIf { provisional },
            ),
        )

        return TableOrderViewModel(
            repository = repository,
            tableSession = tableSession,
            printConfigRepository = printConfigRepository,
            comandaPrinter = comandaPrinter,
            printerService = printerService,
            secureStorage = secureStorage,
            syncOutbox = syncOutbox,
            productsRepository = productsRepository,
            connectivityMonitor = connectivityMonitor,
            timeEntryRepository = mockk(relaxed = true),
            // El despachador REAL (la impresora es la de mentira): «¡MARCHAR!» pasa por él, como la ronda.
            comandaDispatcher = despachador,
            comandasPendientesStore = comandasPendientes,
            draftStore = borradores,
        ).also { subjects += it; it.loadCheck() }
    }

    // MARK: - hz:7f6c365e:D4: entra otra persona mientras la app lee para reimprimir

    /** Toca «Volver a imprimir», [alLeer] pasa a media lectura de la cuenta (o de las impresoras) y la lectura termina después. */
    private fun kotlinx.coroutines.test.TestScope.reimprimeY(enLasImpresoras: Boolean = false, alLeer: (androidx.lifecycle.ViewModelStore) -> Unit): Boolean? {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns ok(attempted = 1, printed = 1)
        val puerta = kotlinx.coroutines.CompletableDeferred<Unit>()
        var reimprimiendo = false
        var deFondo: Boolean? = null
        val vm = buildVm(readOrder = {
            if (reimprimiendo) { deFondo = com.avoqado.pos.core.data.network.CargaDeFondo.activa(); if (!enLasImpresoras) puerta.await() }
            Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = listOf(linea("i1", "Taco"))))
        })
        if (enLasImpresoras) coEvery { printConfigRepository.refresh(any()) } coAnswers { puerta.await() }
        val pantalla = androidx.lifecycle.ViewModelStore().apply { put("Mesas", vm) }
        reimprimiendo = true
        vm.reprintComandas()
        assertTrue("todavía está leyendo", vm.isReprinting.value)
        alLeer(pantalla)
        puerta.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse("el botón no se queda girando", vm.isReprinting.value)
        return deFondo
    }

    private fun salieron(veces: Int) = coVerify(exactly = veces) {
        comandaPrinter.printComandas(any(), any(), "ORD-1", match { it.startsWith("Mesa 5") }, any(), any(), any(), any())
    }

    @Test
    fun `si entra otra persona mientras lee la cuenta, la comanda sale igual`() = runTest {
        val deFondo = reimprimeY { it.clear(); tableSession.clear() }
        salieron(1)
        assertEquals("un 403 le abriría el PIN a quien entró", true, deFondo)
    }

    @Test
    fun `si entra otra persona y abre otra mesa mientras lee las impresoras, sale la de la mesa que se toco`() = runTest {
        reimprimeY(enLasImpresoras = true) {
            it.clear()
            tableSession.start(TableSession.Active(tableId = "t9", tableNumber = "9", areaName = null, orderId = "o9", orderNumber = "ORD-9",
                version = 1, totalCents = 0, mode = TableSession.Mode.ORDERING))
        }
        salieron(1)
    }

    @Test
    fun `si cierran la sesion mientras lee la cuenta, la comanda sale igual`() = runTest {
        reimprimeY { it.clear(); tableSession.clear(); sucursal = null }
        salieron(1)
    }

    @Test
    fun `si cambian de sucursal mientras lee, no sale en las impresoras de la otra`() = runTest {
        reimprimeY { it.clear(); tableSession.clear(); sucursal = "venue-2" }
        salieron(0)
    }

    // MARK: - 🔴 El bug: nada impreso NUNCA es éxito

    @Test
    fun `sin papel no canta exito`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 2, printed = 0, skippedNoPrinter = 0, lastError = errorRealDeLaT3)

        val vm = buildVm()
        vm.reprintComandas()

        assertTrue("nada salió: tiene que verse como fallo", vm.actionIsError.value)
        assertEquals("No se pudo reimprimir la comanda", vm.actionMessage.value)
        assertFalse(
            "el aviso no puede insinuar que la comanda salió",
            vm.actionMessage.value.orEmpty().contains("reimpres", ignoreCase = true),
        )
    }

    @Test
    fun `el motivo se dice en palabras de mesero, no con el error del socket`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = errorRealDeLaT3)

        val vm = buildVm()
        vm.reprintComandas()

        val hint = vm.actionHint.value
        assertNotNull("un fallo sin siguiente paso deja al mesero atorado", hint)
        assertTrue(
            "el timeout debe traducirse a qué revisar: $hint",
            hint!!.contains("no responde") && hint.contains("misma red"),
        )
        // El error crudo (inglés, IPs y puertos) jamás llega a pantalla.
        assertFalse(hint.contains("failed to connect"))
        assertFalse(vm.actionMessage.value.orEmpty().contains("failed to connect"))
    }

    @Test
    fun `cero comandas intentadas tampoco es exito`() = runTest {
        // Ruteo que no produjo ni un plan: no hay papel, luego no hay éxito.
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns ok(attempted = 0, printed = 0)

        val vm = buildVm()
        vm.reprintComandas()

        assertTrue(vm.actionIsError.value)
        assertEquals("No se pudo reimprimir la comanda", vm.actionMessage.value)
    }

    // MARK: - Parcial ≠ completo

    @Test
    fun `parcial no se puede confundir con exito completo`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 3, printed = 1, skippedNoPrinter = 0, lastError = errorRealDeLaT3)

        val vm = buildVm()
        vm.reprintComandas()

        assertTrue("faltaron comandas: es un fallo, no un éxito", vm.actionIsError.value)
        // La cuenta EXACTA importa: el mesero tiene que saber cuántas faltan.
        assertEquals("Sólo se reimprimieron 1 de 3 comandas", vm.actionMessage.value)
        assertTrue(
            "el hint debe decir qué revisar",
            vm.actionHint.value.orEmpty().contains("no responde"),
        )
    }

    @Test
    fun `parcial sin error de impresora manda a revisar las estaciones que faltaron`() = runTest {
        // printed < attempted por estaciones sin impresora, no por un fallo de red.
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 2, printed = 1, skippedNoPrinter = 1, lastError = null)

        val vm = buildVm()
        vm.reprintComandas()

        assertTrue(vm.actionIsError.value)
        assertEquals("Sólo se reimprimieron 1 de 2 comandas", vm.actionMessage.value)
        assertEquals("Revisa las impresoras de las estaciones que faltaron.", vm.actionHint.value)
    }

    @Test
    fun `los cursos se suman entre si — uno bueno y uno malo es parcial`() = runTest {
        // Dos tiempos ⇒ dos llamadas a printComandas. El acumulado manda: 1 de 2.
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            ok(attempted = 1, printed = 1),
            ComandaPrinter.Result(attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = errorRealDeLaT3),
        )

        val vm = buildVm(
            items = listOf(
                linea("i1", "Guacamole", course = "Aperitivos"),
                linea("i2", "Arrachera", course = "Principales"),
            ),
        )
        vm.reprintComandas()

        coVerify(exactly = 2) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertTrue("un curso sin imprimir no puede quedar tapado por el otro", vm.actionIsError.value)
        assertEquals("Sólo se reimprimieron 1 de 2 comandas", vm.actionMessage.value)
    }

    // MARK: - Éxito de verdad

    @Test
    fun `todo impreso canta exito`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns ok(attempted = 2, printed = 2)

        val vm = buildVm()
        vm.reprintComandas()

        assertFalse("salió el papel: no es un error", vm.actionIsError.value)
        assertEquals("2 comandas reimpresas", vm.actionMessage.value)
    }

    @Test
    fun `una sola comanda se anuncia en singular`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns ok(attempted = 1, printed = 1)

        val vm = buildVm()
        vm.reprintComandas()

        assertFalse(vm.actionIsError.value)
        assertEquals("Comanda reimpresa", vm.actionMessage.value)
    }

    // MARK: - Sin impresora resuelta: accionable, nunca silencioso

    @Test
    fun `estaciones sin impresora dicen exactamente que hacer`() = runTest {
        // Hay estación activa (el guard de arriba no aplica), pero ninguna
        // comanda llegó a intentarse: sin impresora resuelta NI default.
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 0, skippedNoPrinter = 1, lastError = null)

        val vm = buildVm()
        vm.reprintComandas()

        assertTrue(vm.actionIsError.value)
        assertEquals("No se reimprimió: no hay impresora para esas estaciones", vm.actionMessage.value)
        assertEquals(
            "Configúralas en Más → Impresoras, o asígnale una impresora de cocina a la sucursal.",
            vm.actionHint.value,
        )
    }

    /**
     * Saltadas PERO con un error de impresora encima: manda el error, porque
     * "configura la estación" sería un consejo equivocado cuando lo que pasó es
     * que la impresora no contestó.
     */
    @Test
    fun `saltadas con error gana el motivo de la impresora`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 2, printed = 0, skippedNoPrinter = 1, lastError = errorRealDeLaT3)

        val vm = buildVm()
        vm.reprintComandas()

        assertTrue(vm.actionIsError.value)
        assertEquals("No se pudo reimprimir la comanda", vm.actionMessage.value)
        assertTrue(vm.actionHint.value.orEmpty().contains("no responde"))
    }

    // MARK: - El Result mismo

    @Test
    fun `los helpers del Result no confunden nada con parcial`() {
        val nada = ComandaPrinter.Result(attempted = 2, printed = 0, skippedNoPrinter = 0, lastError = "x")
        assertTrue(nada.nothingPrinted)
        assertFalse("cero impresas no es 'parcial', es nada", nada.partial)

        val parcial = ComandaPrinter.Result(attempted = 3, printed = 1, skippedNoPrinter = 0, lastError = "x")
        assertFalse(parcial.nothingPrinted)
        assertTrue(parcial.partial)

        val completo = ComandaPrinter.Result(attempted = 2, printed = 2, skippedNoPrinter = 0, lastError = null)
        assertFalse(completo.nothingPrinted)
        assertFalse("todo impreso no es parcial", completo.partial)
    }

    /**
     * El único guard que SÍ corta antes de intentar. Vale porque no existe
     * ninguna impresora de cocina en todo el dispositivo — no es el guard de
     * configuración que la regla offline-first prohíbe (ese exigía estaciones
     * y dejaba sin comandas a un local que sí tenía su impresora).
     */
    @Test
    fun `sin ninguna impresora de cocina avisa antes de intentar`() = runTest {
        val vm = buildVm(config = PrintConfig(), defaultKitchenPrinter = null)
        vm.reprintComandas()

        assertTrue(vm.actionIsError.value)
        assertEquals("No hay ninguna impresora de cocina configurada", vm.actionMessage.value)
        assertEquals("Agrega una en Más → Impresoras y asígnale el rol de Cocina.", vm.actionHint.value)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertFalse("el spinner no puede quedarse prendido", vm.isReprinting.value)
    }

    /**
     * Sin estaciones PERO con impresora de cocina se reimprime igual (fail-open,
     * regla offline-first §4.1a): el ruteo cae a "SIN ESTACIÓN" y sale por la
     * impresora local. Abortar aquí dejaba a un local sin estaciones sin poder
     * reimprimir NADA.
     */
    @Test
    fun `sin estaciones pero con impresora de cocina se reimprime igual`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns ok(attempted = 1, printed = 1)

        val vm = buildVm(config = PrintConfig(), defaultKitchenPrinter = impresoraCocina)
        vm.reprintComandas()

        coVerify(exactly = 1) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertFalse(vm.actionIsError.value)
        assertEquals("Comanda reimpresa", vm.actionMessage.value)
    }

    // MARK: - D18: reimprimir y marchar rutean por la CATEGORÍA, igual que la primera impresión

    /**
     * La línea de la cuenta no trae `categoryId`: antes se mandaba `null` y un producto ruteado sólo por su
     * categoría (Bebidas → Barra) se reimprimía o se marchaba en la estación por omisión (Cocina). Se lee del
     * catálogo guardado, que es de donde la saca el carrito en la primera impresión (`printRoundComandas`).
     */
    @Test
    fun reimprimir_y_marchar_respetan_la_estacion_de_la_categoria() = runTest {
        val config = PrintConfig(
            printers = listOf(PrinterInfo(id = "pr1", name = "Cocina", connectionType = "NETWORK", address = "192.168.1.50:9100")),
            stations = listOf(
                StationInfo(id = "st-cocina", name = "Cocina", printerId = "pr1", isDefault = true, active = true),
                StationInfo(id = "st-barra", name = "Barra", printerId = "pr1", active = true),
            ),
            defaultStationId = "st-cocina",
            categoryRouting = listOf(CategoryRoute(categoryId = "cat-bebidas", printStationId = "st-barra")),
        )
        val planes = mutableListOf<List<TicketPlan>>()
        coEvery { comandaPrinter.printComandas(capture(planes), any(), any(), any(), any(), any(), any(), any()) } returns ok(attempted = 1, printed = 1)

        val vm = buildVm(
            items = listOf(linea("i1", "Limonada")), // productId = "prod-i1", sin estación propia
            config = config,
            catalogo = listOf(Product(id = "prod-i1", name = "Limonada", categoryId = "cat-bebidas")),
        )
        vm.reprintComandas()
        vm.marcharCourse(null)
        esperarAviso(vm, "¡Marchando Inmediato!")

        assertEquals("una llamada por reimprimir y otra por marchar", 2, planes.size)
        assertEquals("reimprimir sale a Barra", listOf("st-barra"), planes[0].map { it.stationId })
        assertEquals("marchar sale a Barra", listOf("st-barra"), planes[1].map { it.stationId })
    }

    /** hz:0dc01bdd:D1: el mesero puso «Para llevar» en «Cumplimiento» y la cocina sólo leía «Mesa 5». */
    @Test
    fun `D1 reimprimir y marchar dicen Para llevar junto a la mesa`() = runTest {
        val tipos = mutableListOf<String>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), capture(tipos), any(), any(), any(), any()) } returns ok(attempted = 1, printed = 1)

        val vm = buildVm(order = OrderDetail(id = "o1", orderNumber = "ORD-1", orderType = "TAKEOUT", items = listOf(linea("i1", "Taco"))))
        vm.reprintComandas()
        vm.marcharCourse(null)
        esperarAviso(vm, "¡Marchando Inmediato!")

        assertEquals(listOf("Mesa 5 · Para llevar · REIMPRESIÓN", "Mesa 5 · Para llevar · ¡MARCHAR Inmediato!"), tipos)
    }

    // MARK: - «No lleva comanda» (10-nov-2026)

    /**
     * Reimprimir una mesa de puros productos de tienda (su categoría va a una estación creada sin comanda) no manda papel y
     * lo dice en neutro: no es un error. Marchar ese tiempo tampoco imprime.
     */
    @Test
    fun reimprimir_solo_tienda_dice_no_llevan() = runTest {
        val config = PrintConfig(
            printers = listOf(PrinterInfo(id = "pr1", name = "Cocina", connectionType = "NETWORK", address = "192.168.1.50:9100")),
            stations = listOf(
                StationInfo(id = "st-cocina", name = "Cocina", printerId = "pr1", isDefault = true, active = true),
                StationInfo(id = "st-tienda", name = "Tienda", active = true, sendsComanda = false),
            ),
            defaultStationId = "st-cocina",
            categoryRouting = listOf(CategoryRoute(categoryId = "cat-tienda", printStationId = "st-tienda")),
        )
        val vm = buildVm(
            items = listOf(linea("i1", "Takis")),
            config = config,
            catalogo = listOf(Product(id = "prod-i1", name = "Takis", categoryId = "cat-tienda")),
        )

        vm.reprintComandas()
        assertEquals(com.avoqado.pos.printing.data.EstadoDeComanda.SinComanda.MENSAJE, vm.actionMessage.value)
        assertFalse("no es un error", vm.actionIsError.value)

        vm.consumeActionMessage()
        vm.marcharCourse(null)
        esperarAviso(vm, com.avoqado.pos.printing.data.EstadoDeComanda.SinComanda.MENSAJE)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Codex código r1 #3: marchar un tiempo de puros productos «Sin comanda» no manda nada; el mesero no puede leer
     * «¡Marchando!» (iría a la cocina a buscar un papel que no salió). Lee lo mismo que al reimprimir, en neutro.
     */
    @Test
    fun marchar_solo_sin_comanda_dice_no_llevan() = runTest {
        val config = PrintConfig(
            stations = listOf(StationInfo(id = "st-tienda", name = "Tienda", active = true, sendsComanda = false)),
            categoryRouting = listOf(CategoryRoute(categoryId = "cat-tienda", printStationId = "st-tienda")),
        )
        val vm = buildVm(
            items = listOf(linea("i1", "Takis")),
            config = config,
            catalogo = listOf(Product(id = "prod-i1", name = "Takis", categoryId = "cat-tienda")),
        )

        vm.marcharCourse(null)

        esperarAviso(vm, com.avoqado.pos.printing.data.EstadoDeComanda.SinComanda.MENSAJE)
        assertFalse("no es un error", vm.actionIsError.value)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    // MARK: - hz:d97109a2:D4 · «¡MARCHAR!» sólo dice «¡Marchando…!» si el papel salió

    private fun fallo(planes: List<TicketPlan>, estacion: String = "Cocina") = ComandaPrinter.Result(
        attempted = planes.size, printed = 0, skippedNoPrinter = 0, lastError = errorRealDeLaT3,
        failedStations = listOf(estacion), failedPlans = planes,
    )

    /** El aviso sale un instante antes de que el despacho termine: se toca hasta que deje de decir «ya se está mandando». */
    private fun esperarQueTermine(vm: TableOrderViewModel, tiempo: String) {
        val limite = System.currentTimeMillis() + 5_000
        do { vm.marcharCourse(tiempo) } while (vm.actionMessage.value == "$tiempo ya se está mandando a cocina" && System.currentTimeMillis() < limite)
    }

    private val cocinaYBarra = PrintConfig(
        printers = listOf(PrinterInfo(id = "pr1", name = "Cocina", connectionType = "NETWORK", address = "192.168.1.50:9100")),
        stations = listOf(
            StationInfo(id = "st-cocina", name = "Cocina", printerId = "pr1", isDefault = true, active = true),
            StationInfo(id = "st-barra", name = "Barra", printerId = "pr1", active = true),
        ),
        defaultStationId = "st-cocina",
        categoryRouting = listOf(CategoryRoute(categoryId = "cat-bebidas", printStationId = "st-barra")),
    )

    private val platoFuerte = listOf(linea("i1", "Arrachera", course = "Plato fuerte"))

    @Test
    fun `marchar con la impresora apagada no dice Marchando - avisa y lo guarda para cuando vuelva`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers { fallo(firstArg()) }
        val pendientes = libreta()
        val vm = buildVm(items = platoFuerte, comandasPendientes = pendientes)
        val vistos = mutableListOf<String?>()
        val mirando = CoroutineScope(Dispatchers.Unconfined).launch { vm.actionMessage.collect { synchronized(vistos) { vistos += it } } }

        vm.marcharCourse("Plato fuerte")

        esperarAviso(vm, "No salió la comanda de: Cocina")
        assertTrue("tiene que verse como fallo", vm.actionIsError.value)
        assertEquals(TableOrderViewModel.PISTA_COMANDA_REINTENTO, vm.actionHint.value)
        mirando.cancel()
        assertFalse("nunca lo dijo, ni un instante", synchronized(vistos) { vistos.any { it?.contains("Marchando") == true } })
        assertEquals("Mesa 5 · ¡MARCHAR Plato fuerte!", pendientes.pendientes.value.single().trabajo?.orderType)
        coVerify(exactly = 6) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    private fun negrita(texto: String) = com.avoqado.pos.printing.data.model.MARCA_NEGRITA_ENCABEZADO + texto

    private fun reloj(pendientes: ComandasPendientesStore, despachador: ComandaDispatcher) =
        com.avoqado.pos.printing.data.ReplayDeComandasPendientes(pendientes, despachador)

    /** La caja no sabe qué vio la cocina: cada toque manda el tiempo completo, con su leyenda y su hora. */
    @Test
    fun `cada toque manda el tiempo completo, con lo nuevo, y la hoja lo dice con su hora`() = runTest {
        val hojas = java.util.concurrent.CopyOnWriteArrayList<Pair<String, List<String>>>()
        val leyendas = java.util.concurrent.CopyOnWriteArrayList<String>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            hojas += arg<String>(3) to firstArg<List<TicketPlan>>().flatMap { p -> p.lines.flatMap { it.orderItemIds } }
            leyendas += arg<List<String>?>(7)!!.single()
            ok(attempted = 1, printed = 1)
        }
        var cuenta = platoFuerte
        val vm = buildVm(readOrder = { Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = cuenta)) })
        vm.marcharCourse("Plato fuerte")
        esperarAviso(vm, "¡Marchando Plato fuerte!")

        cuenta = platoFuerte + linea("i2", "Salmón", course = "Plato fuerte")
        vm.loadCheck()
        vm.consumeActionMessage()
        esperarQueTermine(vm, "Plato fuerte")
        esperarAviso(vm, "¡Marchando Plato fuerte!")

        val titulo = "Mesa 5 · ¡MARCHAR Plato fuerte!"
        assertEquals(listOf(titulo to listOf("i1"), titulo to listOf("i1", "i2")), hojas.toList())
        assertTrue(leyendas.toString(), leyendas.all { it.matches(Regex(negrita("TIEMPO COMPLETO · \\d\\d:\\d\\d"))) })
    }

    /** Barra no contestó, la cuenta se movió de mesa y llegó una bebida nueva: la hoja completa ocupa el lugar de la pendiente. */
    @Test
    fun `otro toque con una estacion pendiente manda todo y el reloj ya no la repite`() = runTest {
        var barraPrendida = false
        val enviados = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val planes = firstArg<List<TicketPlan>>()
            enviados += planes.flatMap { p -> p.lines.flatMap { it.orderItemIds } }
            if (barraPrendida) ok(attempted = planes.size, printed = planes.size)
            else fallo(planes.filter { it.stationId == "st-barra" }, "Barra").copy(attempted = planes.size, printed = planes.size - 1)
        }
        val bebidas = listOf("i2" to "Limonada", "i3" to "Agua").map { (id, n) -> Product(id = "prod-$id", name = n, categoryId = "cat-bebidas") }
        var cuenta = listOf(linea("i1", "Arrachera", "Plato fuerte"), linea("i2", "Limonada", "Plato fuerte"))
        val pendientes = libreta()
        val despachador = despachadorReal()
        val vm = buildVm(config = cocinaYBarra, catalogo = bebidas, comandasPendientes = pendientes, despachador = despachador,
            readOrder = { Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = cuenta)) })
        vm.marcharCourse("Plato fuerte")
        esperarAviso(vm, "No salió la comanda de: Barra")
        assertEquals(1, pendientes.pendientes.value.size)

        cuenta = cuenta + linea("i3", "Agua", "Plato fuerte")
        vm.loadCheck()
        tableSession.start(tableSession.current()!!.copy(tableNumber = "8"))
        barraPrendida = true
        esperarQueTermine(vm, "Plato fuerte")

        esperarAviso(vm, "¡Marchando Plato fuerte!")
        assertEquals(listOf("i1", "i2", "i3"), enviados.last().sorted())
        assertNull("nada que repetir", reloj(pendientes, despachador).intentarAhora())
        assertTrue(pendientes.vigentes().isEmpty())
    }

    /** Lo que sale después lo manda el reloj: sólo a la estación que falta y marcado con la hora en que se pidió. */
    @Test
    fun `el reloj manda solo la estacion que falta, ATRASADA con su hora, y otro fallo no pierde que es una marcha`() = runTest {
        var barraPrendida = false
        val enviados = java.util.concurrent.CopyOnWriteArrayList<Pair<List<String?>, List<String>?>>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val planes = firstArg<List<TicketPlan>>()
            enviados += planes.map { it.stationId } to arg<List<String>?>(7)
            if (barraPrendida) ok(attempted = planes.size, printed = planes.size)
            else fallo(planes.filter { it.stationId == "st-barra" }, "Barra").copy(attempted = planes.size, printed = planes.size - 1)
        }
        val pendientes = libreta()
        val despachador = despachadorReal()
        val vm = buildVm(
            items = listOf(linea("i1", "Arrachera", "Plato fuerte"), linea("i2", "Limonada", "Plato fuerte")), config = cocinaYBarra,
            catalogo = listOf(Product(id = "prod-i2", name = "Limonada", categoryId = "cat-bebidas")),
            comandasPendientes = pendientes, despachador = despachador,
        )
        vm.marcharCourse("Plato fuerte")
        esperarAviso(vm, "No salió la comanda de: Barra")

        reloj(pendientes, despachador).intentarAhora()
        assertEquals(setOf("i2|Plato fuerte"), pendientes.vigentes().single().trabajo!!.llavesDeMarcha)
        barraPrendida = true
        reloj(pendientes, despachador).intentarAhora()

        val (estaciones, leyenda) = enviados.last()
        assertEquals(listOf<String?>("st-barra"), estaciones)
        assertEquals(negrita("TIEMPO COMPLETO"), leyenda!!.first())
        assertTrue(leyenda.last().contains(Regex("ATRASADA · se pidió a las \\d\\d:\\d\\d")))
        assertTrue(pendientes.vigentes().isEmpty())
    }

    /** El reloj y el mesero no imprimen la misma hoja a la vez, en ningún orden. */
    @Test
    fun `mientras el reloj imprime la pendiente otro toque espera, y mientras el mesero marcha el reloj espera`() = runTest {
        var puerta = kotlinx.coroutines.CompletableDeferred<Unit>()
        var responde = false
        val llamadas = java.util.concurrent.atomic.AtomicInteger()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            llamadas.incrementAndGet()
            if (responde) puerta.await()
            fallo(firstArg())
        }
        val pendientes = libreta()
        val despachador = despachadorReal()
        val vm = buildVm(items = platoFuerte, comandasPendientes = pendientes, despachador = despachador)
        vm.marcharCourse("Plato fuerte")
        esperarAviso(vm, "No salió la comanda de: Cocina")
        responde = true

        llamadas.set(0)
        val delReloj = CoroutineScope(Dispatchers.Default).launch { reloj(pendientes, despachador).intentarAhora() }
        while (llamadas.get() == 0) Thread.sleep(5)
        vm.marcharCourse("Plato fuerte")
        assertEquals("Plato fuerte ya se está mandando a cocina", vm.actionMessage.value)
        puerta.complete(Unit)
        kotlinx.coroutines.runBlocking { delReloj.join() }
        assertEquals(1, llamadas.get())

        puerta = kotlinx.coroutines.CompletableDeferred()
        llamadas.set(0)
        esperarQueTermine(vm, "Plato fuerte")
        while (llamadas.get() == 0) Thread.sleep(5)
        assertNull("el reloj no manda la vieja", reloj(pendientes, despachador).intentarAhora())
        assertEquals(1, llamadas.get())
        puerta.complete(Unit)
    }

    private fun hojaDeMarcha(vararg renglones: String) = com.avoqado.pos.printing.data.TrabajoPendiente(
        planes = listOf(TicketPlan(stationId = "st-barra", unrouted = false, lines = renglones.map {
            com.avoqado.pos.printing.routing.ConsolidatedLine(orderItemIds = listOf(it), productName = it, quantity = 1, modifiers = emptyList(), notes = null)
        })),
        config = cocinaYBarra, orderNumber = "ORD-1", orderType = "Mesa 5", serverName = null, comboNames = emptyMap(), venueId = "venue-1", orderId = "o1",
        marcha = "Plato fuerte",
    )

    private fun noSalio(t: com.avoqado.pos.printing.data.TrabajoPendiente) =
        com.avoqado.pos.printing.data.EstadoDeComanda.NoSalio(listOf("Barra"), "La impresora no respondió.", "ORD-1", trabajo = t)

    /** La app puede morir entre dos escrituras: en disco siempre hay una hoja, la vieja o la nueva. */
    @Test
    fun `la hoja nueva ocupa el lugar de la pendiente en una sola escritura`() {
        val escrituras = mutableListOf<String>()
        val disco = discoEnMemoria()
        val pendientes = libreta(object : AlmacenDeTexto by disco {
            override fun escribir(texto: String): Boolean { escrituras += texto; return disco.escribir(texto) }
        })
        pendientes.guardar(noSalio(hojaDeMarcha("i2")))
        escrituras.clear()

        pendientes.apartar(hojaDeMarcha("i1", "i2"))

        assertEquals(1, escrituras.size)
        assertEquals(hojaDeMarcha("i1", "i2"), libreta(disco).vigentes().single().trabajo)
        assertTrue("su aviso ya no se ve: va en camino", pendientes.pendientes.value.isEmpty())
    }

    /** Negocio sin estaciones: a Barra le falta su hoja de «Plato fuerte» y el mesero vuelve a marchar. @return las hojas que quedan pendientes. */
    private fun marcharOtraVezSinEstaciones(barraSigueImprimiendo: Boolean, alImprimir: (List<String?>) -> Unit = {}): List<List<String?>> {
        fun cocina(id: String, auto: Boolean) = com.avoqado.pos.printing.data.model.SavedPrinter(
            id = id, name = id, connectionType = "wifi", address = "192.168.1.5", roles = listOf("kitchen"), autoPrintKitchenTickets = auto,
        )
        every { printerService.getPrinters(PrinterRole.KITCHEN) } returns listOf(cocina("p1", true), cocina("p2", barraSigueImprimiendo))
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            alImprimir(firstArg<List<TicketPlan>>().map { it.stationId })
            ok(attempted = 1, printed = 1)
        }
        val pendientes = libreta()
        val deBarra = hojaDeMarcha("i1").let { h -> h.copy(config = PrintConfig(), planes = h.planes.map { it.copy(stationId = "impresora:p2") }) }
        pendientes.guardar(noSalio(deBarra))
        val vm = buildVm(items = platoFuerte, config = PrintConfig(), comandasPendientes = pendientes)
        vm.marcharCourse("Plato fuerte")
        esperarAviso(vm, "¡Marchando Plato fuerte!")
        return pendientes.vigentes().map { p -> p.trabajo!!.planes.map { it.stationId } }
    }

    @Test
    fun `sin estaciones, la hoja nueva ocupa el lugar de la que le faltaba a una impresora`() = runTest {
        assertEquals(emptyList<List<String?>>(), marcharOtraVezSinEstaciones(barraSigueImprimiendo = true))
    }

    /** Codex r12 #1: el gerente apagó las comandas de Barra; la hoja nueva no va ahí, así que la que le faltaba no se borra. */
    @Test
    fun `sin estaciones, la hoja nueva no borra la de una impresora a la que ya no va`() = runTest {
        assertEquals(listOf(listOf<String?>("impresora:p2")), marcharOtraVezSinEstaciones(barraSigueImprimiendo = false))
    }

    /** Codex r13 #2: se decide a qué impresoras va UNA vez; un ajuste entre guardar e imprimir no puede dejar a Barra sin hoja. */
    @Test
    fun `sin estaciones, se imprime en las mismas impresoras que se guardaron`() = runTest {
        val impresos = java.util.concurrent.CopyOnWriteArrayList<List<String?>>()
        marcharOtraVezSinEstaciones(barraSigueImprimiendo = true) { impresos += it }
        assertEquals(listOf(listOf<String?>("impresora:p1", "impresora:p2")), impresos)
    }

    @Test
    fun `una hoja pendiente con algo que la nueva no trae, o de otro tiempo o estacion, se queda`() {
        val pendientes = libreta()
        val movida = hojaDeMarcha("i2", "i9")
        val postre = hojaDeMarcha("i2").copy(marcha = "Postres")
        val ronda = hojaDeMarcha("i2").copy(marcha = null)
        // El producto pasó de Cocina a Barra: la nueva no le lleva nada a Cocina, y Barra podría no tener impresora.
        val deCocina = hojaDeMarcha("i2").let { it.copy(planes = it.planes.map { p -> p.copy(stationId = "st-cocina") }) }
        listOf(movida, postre, ronda, deCocina).forEach { pendientes.guardar(noSalio(it)) }

        pendientes.apartar(hojaDeMarcha("i1", "i2"))

        assertEquals(listOf(movida, postre, ronda, deCocina), pendientes.vigentes().map { it.trabajo })
    }

    /** Cambiaron de sucursal mientras cargaba la configuración: la hoja no se guarda con las estaciones de la otra. */
    @Test
    fun `la hoja se arma con las estaciones de su sucursal`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers { fallo(firstArg()) }
        val pendientes = libreta()
        val vm = buildVm(items = platoFuerte, config = cocinaYBarra, comandasPendientes = pendientes)
        every { printConfigRepository.getCurrentConfig() } returns configConEstacion

        vm.marcharCourse("Plato fuerte")
        esperarAviso(vm, "No salió la comanda de: Cocina")

        assertEquals("st-cocina", pendientes.vigentes().single().trabajo!!.planes.single().stationId)
    }

    /** Cocina ya recibió la suya y la app se cierra mientras insiste con Barra: al reabrir sólo falta Barra. */
    @Test
    fun `si la app muere con Barra pendiente, en disco solo queda Barra - y tocar tras reabrir manda todo sin dejar la vieja`() = runTest {
        esperaDelReintento = { kotlinx.coroutines.awaitCancellation() }
        val estaciones = java.util.concurrent.CopyOnWriteArrayList<List<String?>>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val planes = firstArg<List<TicketPlan>>()
            estaciones += planes.map { it.stationId }
            if (estaciones.size > 1) ok(attempted = planes.size, printed = planes.size)
            else fallo(planes.filter { it.stationId == "st-barra" }, "Barra").copy(attempted = planes.size, printed = planes.size - 1)
        }
        val disco = discoEnMemoria()
        val dos = listOf(linea("i1", "Arrachera", "Plato fuerte"), linea("i2", "Limonada", "Plato fuerte"))
        val bebidas = listOf(Product(id = "prod-i2", name = "Limonada", categoryId = "cat-bebidas"))
        val vm = buildVm(items = dos, config = cocinaYBarra, catalogo = bebidas, comandasPendientes = libreta(disco))
        vm.marcharCourse("Plato fuerte")
        esperarAviso(vm, "Todavía no sale la comanda de: Barra")

        val alReabrir = libreta(disco)
        assertEquals(listOf<String?>("st-barra"), alReabrir.vigentes().single().trabajo!!.planes.map { it.stationId })

        val otra = buildVm(items = dos, config = cocinaYBarra, catalogo = bebidas, comandasPendientes = alReabrir)
        otra.marcharCourse("Plato fuerte")
        esperarAviso(otra, "¡Marchando Plato fuerte!")
        assertEquals(setOf<String?>("st-cocina", "st-barra"), estaciones.last().toSet())
        assertTrue("el reloj ya no manda la vieja", alReabrir.vigentes().isEmpty())
    }

    @Test
    fun `un ajuste de hora hacia atras no borra la hoja que se esta imprimiendo`() = runTest {
        val disco = discoEnMemoria()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        val pendientes = libreta(disco)
        buildVm(items = platoFuerte, comandasPendientes = pendientes).marcharCourse("Plato fuerte")
        coVerify(timeout = 5_000, exactly = 1) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }

        pendientes.vigentes(System.currentTimeMillis() - 60 * 60_000)

        assertEquals("sigue en disco", 1, libreta(disco).vigentes().size)
    }

    @Test
    fun `una hoja que se rinde con el reloj atrasado sigue pendiente`() {
        val config = cocinaYBarra
        val trabajo = com.avoqado.pos.printing.data.TrabajoPendiente(
            planes = listOf(TicketPlan(stationId = "st-cocina", unrouted = false, lines = emptyList())),
            config = config, orderNumber = "ORD-1", orderType = "Mesa 5", serverName = null, comboNames = emptyMap(), venueId = "venue-1", orderId = "o1",
        )
        val pendientes = libreta()
        val hora = System.currentTimeMillis()
        pendientes.apartar(trabajo, ahora = hora)
        val atrasado = hora - 60 * 60_000
        pendientes.reemplazar(trabajo, com.avoqado.pos.printing.data.EstadoDeComanda.NoSalio(listOf("Cocina"), "La impresora no respondió.", "ORD-1", trabajo = trabajo), ahora = atrasado)

        assertEquals(1, pendientes.vigentes(atrasado + 60_000).size)
    }

    /** La app se cierra mientras insiste: la hoja ya estaba en disco y al reabrir el reloj la saca. */
    @Test
    fun `la hoja se apunta antes de imprimir y sobrevive a que la app muera, sin que el reloj la tome mientras`() = runTest {
        val puerta = kotlinx.coroutines.CompletableDeferred<Unit>()
        val disco = discoEnMemoria()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { puerta.await(); ok(attempted = 1, printed = 1) }
        val pendientes = libreta(disco)
        val vm = buildVm(items = platoFuerte, comandasPendientes = pendientes)

        vm.marcharCourse("Plato fuerte")
        coVerify(timeout = 5_000, exactly = 1) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }

        assertTrue("en esta app todavía va en camino: ni aviso ni reloj", pendientes.vigentes().isEmpty())
        assertEquals("Mesa 5 · ¡MARCHAR Plato fuerte!", libreta(disco).vigentes().single().trabajo?.orderType)

        puerta.complete(Unit)
        esperarAviso(vm, "¡Marchando Plato fuerte!")
        assertTrue("ya salió: al reabrir no se repite", libreta(disco).vigentes().isEmpty())
    }

    @Test
    fun `marchar a dos estaciones y falla una - se dice cual falto y no se reimprime la que salio`() = runTest {
        val enviados = java.util.concurrent.CopyOnWriteArrayList<List<String?>>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val planes = firstArg<List<TicketPlan>>()
            enviados += planes.map { it.stationId }
            fallo(planes.filter { it.stationId == "st-barra" }, "Barra").copy(attempted = planes.size, printed = planes.size - 1)
        }
        val vm = buildVm(
            items = listOf(linea("i1", "Arrachera", "Plato fuerte"), linea("i2", "Limonada", "Plato fuerte")),
            config = cocinaYBarra,
            catalogo = listOf(Product(id = "prod-i2", name = "Limonada", categoryId = "cat-bebidas")),
        )

        vm.marcharCourse("Plato fuerte")

        esperarAviso(vm, "No salió la comanda de: Barra")
        assertTrue(vm.actionIsError.value)
        assertEquals(setOf("st-cocina", "st-barra"), enviados.first().toSet())
        assertEquals("insistió los 6 intentos", 6, enviados.size)
        assertTrue("la cocina ya tiene su papel: sólo se insiste con Barra", enviados.drop(1).all { it == listOf("st-barra") })
    }

    @Test
    fun `mientras insiste lo dice, otro toque no manda otro papel, y al salir dice Marchando`() = runTest {
        val puerta = kotlinx.coroutines.CompletableDeferred<Unit>()
        esperaDelReintento = { puerta.await() }
        val llamadas = java.util.concurrent.atomic.AtomicInteger()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            if (llamadas.incrementAndGet() == 1) fallo(firstArg()) else ok(attempted = 1, printed = 1)
        }
        val vm = buildVm(items = platoFuerte)

        vm.marcharCourse("Plato fuerte")
        esperarAviso(vm, "Todavía no sale la comanda de: Cocina")
        assertTrue("no es un éxito", vm.actionIsError.value)

        vm.consumeActionMessage()
        vm.marcharCourse("Plato fuerte")
        assertEquals("Plato fuerte ya se está mandando a cocina", vm.actionMessage.value)

        puerta.complete(Unit)
        esperarAviso(vm, "¡Marchando Plato fuerte!")
        assertFalse(vm.actionIsError.value)
        assertEquals("un papel: el intento fallido y el bueno", 2, llamadas.get())
    }

    /** El mesero toca «¡MARCHAR!» y regresa al plano: el papel sigue su camino y, si no sale, queda guardado. */
    @Test
    fun `cerrar la mesa no cancela el marchar`() = runTest {
        val puerta = kotlinx.coroutines.CompletableDeferred<Unit>()
        val enLaImpresora = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            enLaImpresora.complete(Unit)
            puerta.await()
            fallo(firstArg())
        }
        val pendientes = libreta()
        val despachador = despachadorReal()
        val vm = buildVm(items = platoFuerte, comandasPendientes = pendientes, despachador = despachador)

        vm.marcharCourse("Plato fuerte")
        vm.viewModelScope.cancel()
        // hz:8d44b903:D1: el segundo buildVm vuelve a armar los simulados que el despacho lee en otro hilo, y MockK truena si se
        // arma uno mientras otro hilo lo usa («Bad recording sequence»): el despacho caía y soltaba su turno antes de tiempo.
        val limiteDeEntrada = System.currentTimeMillis() + 5_000
        while (!enLaImpresora.isCompleted && System.currentTimeMillis() < limiteDeEntrada) Thread.sleep(5)
        assertTrue("el primer papel ya está en la impresora", enLaImpresora.isCompleted)
        // Vuelve a entrar a la mesa (otra pantalla) y toca otra vez: el primero sigue en camino.
        val otraVez = buildVm(items = platoFuerte, comandasPendientes = pendientes, despachador = despachador)
        otraVez.marcharCourse("Plato fuerte")
        assertEquals("Plato fuerte ya se está mandando a cocina", otraVez.actionMessage.value)
        puerta.complete(Unit)

        val limite = System.currentTimeMillis() + 5_000
        while (pendientes.pendientes.value.isEmpty() && System.currentTimeMillis() < limite) Thread.sleep(5)
        assertEquals("Mesa 5 · ¡MARCHAR Plato fuerte!", pendientes.pendientes.value.single().trabajo?.orderType)
    }

    @Test
    fun `una cuenta en camino no detiene el marchar de otra cuenta de la mesa`() = runTest {
        val puerta = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { puerta.await(); ok(attempted = 1, printed = 1) }
        var cuenta = OrderDetail(id = "o1", orderNumber = "ORD-1", items = platoFuerte)
        val vm = buildVm(readOrder = { Result.success(cuenta) })
        vm.marcharCourse("Plato fuerte")

        cuenta = OrderDetail(id = "o2", orderNumber = "ORD-2", items = listOf(linea("i7", "Salmón", "Plato fuerte")))
        tableSession.start(tableSession.current()!!.copy(orderId = "o2", orderNumber = "ORD-2"))
        vm.loadCheck()
        vm.marcharCourse("Plato fuerte")
        puerta.complete(Unit)

        coVerify(timeout = 5_000, exactly = 2) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /** Con internet lento la otra cuenta tarda en cargar: sus productos no pueden ser todavía los de la anterior. */
    @Test
    fun `al cambiar de cuenta no se marchan los platos de la anterior con el folio nuevo`() = runTest {
        var cargas = 0
        val vm = buildVm(readOrder = {
            if (cargas++ > 0) kotlinx.coroutines.awaitCancellation()
            Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = platoFuerte))
        })
        assertNotNull("la primera cuenta ya cargó", vm.check.value)

        assertNotNull(vm.switchToCheck(OpenCheckSummary(id = "o2", orderNumber = "ORD-2")))
        vm.marcharCourse("Plato fuerte")

        assertEquals("No hay productos en ese tiempo", vm.actionMessage.value)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `el Marchando de una cuenta no sale encima de otra cuenta`() = runTest {
        val puerta = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { puerta.await(); ok(attempted = 1, printed = 1) }
        val pendientes = libreta()
        val vm = buildVm(items = platoFuerte, comandasPendientes = pendientes)
        vm.marcharCourse("Plato fuerte")

        tableSession.start(tableSession.current()!!.copy(orderId = "o2", orderNumber = "ORD-2"))
        puerta.complete(Unit)
        val limite = System.currentTimeMillis() + 5_000
        while (pendientes.tomarMarcha(setOf("i1|Plato fuerte")) == null && System.currentTimeMillis() < limite) Thread.sleep(5)
        Thread.sleep(200) // el aviso, si saliera, sale justo después de soltar el turno

        assertNull(vm.actionMessage.value)
    }

    @Test
    fun `marchar sin ninguna impresora de cocina dice que no hay`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            ComandaPrinter.Result(attempted = 1, printed = 0, skippedNoPrinter = 1, lastError = null, skippedStations = listOf("SIN ESTACIÓN"), skippedPlans = firstArg())
        }
        every { printerService.savedPrinters } returns MutableStateFlow(emptyList())
        val vm = buildVm(items = platoFuerte, config = PrintConfig(), defaultKitchenPrinter = null)

        vm.marcharCourse("Plato fuerte")

        esperarAviso(vm, "No hay ninguna impresora de cocina configurada")
        assertTrue(vm.actionIsError.value)
    }

    // MARK: - hz:ffa5d034:D4 · «¡MARCHAR!» también lo que sigue «Por sincronizar» (sin internet)

    private val postres = ServiceCourseSnapshot("desserts", "Postres", "STANDARD")

    /** Un platillo de una ronda mandada sin internet (su id es el del carrito, no el del SERVIDOR). */
    private fun enCola(id: String, nombre: String, tiempo: ServiceCourseSnapshot? = postres) =
        PendingLine(CartItem(id = id, type = CartItemType.ProductItem("prod-$id"), name = nombre, unitPrice = 8000, serviceCourse = tiempo), null)

    /** Los mismos platillos cuando la ronda ya llegó: id del SERVIDOR y la llave de la ronda. */
    private fun yaEnLaCuenta(id: String, nombre: String, llave: String) = linea(id, nombre, "Postres").copy(externalId = llave)

    /** Cada hoja que pidió la impresora: folio, título y platillos. */
    private fun hojasImpresas(responder: (List<TicketPlan>) -> ComandaPrinter.Result = { ok(1, 1) }): List<Triple<String, String, List<String>>> {
        val hojas = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String, List<String>>>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val planes = firstArg<List<TicketPlan>>()
            hojas += Triple(arg(2), arg(3), planes.flatMap { p -> p.lines.map { "${it.quantity} ${it.productName}" } })
            responder(planes)
        }
        return hojas
    }

    /** Mesa abierta sin internet: la hoja lleva el folio de la ronda y el platillo completo, a la estación de su categoría. */
    @Test
    fun `sin internet se marcha lo que sigue por sincronizar, igual que salio en su ronda`() = runTest {
        val planes = java.util.concurrent.CopyOnWriteArrayList<TicketPlan>()
        val hojas = hojasImpresas { planes += it; ok(1, 1) }
        val flan = enCola("c1", "Flan").let { it.copy(item = it.item.copy(quantity = 2, itemNote = "sin nuez",
            selectedModifiers = listOf(SelectedModifier("", "", "m1", "Cajeta", 0, note = "aparte")))) }
        val vm = buildVm(rondas = mapOf("r1" to listOf(flan, enCola("c2", "Limonada"), enCola("c3", "Sopa", null))), provisional = true,
            config = cocinaYBarra, catalogo = listOf(Product(id = "prod-c2", name = "Limonada", categoryId = "cat-bebidas")))

        vm.marcharCourse("Postres")

        esperarAviso(vm, "¡Marchando Postres!")
        assertEquals(listOf(Triple("LOCAL-001", "Mesa 5 · ¡MARCHAR Postres!", listOf("2 Flan", "1 Limonada"))),
            hojas.map { it.copy(third = it.third.sortedDescending()) })
        assertEquals(setOf("st-cocina" to "Flan", "st-barra" to "Limonada"), planes.flatMap { p -> p.lines.map { p.stationId to it.productName } }.toSet())
        val renglon = planes.flatMap { it.lines }.single { it.productName == "Flan" }
        assertEquals("sin nuez", renglon.notes)
        assertEquals(com.avoqado.pos.tables.data.renglonDeCocinaDeRonda(flan).modifiers, renglon.modifiers)
    }

    /** Las piezas de un combo salen bajo el nombre del combo, como en su ronda. */
    @Test
    fun `el combo por sincronizar conserva su nombre en la hoja de marchar`() = runTest {
        hojasImpresas()
        val pieza = enCola("c1", "Flan").let { it.copy(item = it.item.copy(promotionInstanceId = "i1", promotionGroupId = "g1", promotionName = "Menú del día")) }
        val vm = buildVm(rondas = mapOf("r1" to listOf(pieza)), provisional = true)

        vm.marcharCourse("Postres")
        esperarAviso(vm, "¡Marchando Postres!")

        coVerify { comandaPrinter.printComandas(any(), any(), any(), any(), any(), match { it.values.toSet() == setOf("Menú del día") }, any(), any()) }
    }

    @Test
    fun `lo marchado en la cola que ya sincronizo se puede volver a marchar, completo`() = runTest {
        val hojas = hojasImpresas()
        val disco = discoEnMemoria()
        val vm = buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan"))), provisional = true, comandasPendientes = libreta(disco))
        vm.marcharCourse("Postres")
        esperarAviso(vm, "¡Marchando Postres!")

        val despues = buildVm(items = listOf(yaEnLaCuenta("srv-1", "Flan", "sync:r1:0")), comandasPendientes = libreta(disco))
        esperarQueTermine(despues, "Postres")

        esperarAviso(despues, "¡Marchando Postres!")
        assertEquals(List(2) { "Mesa 5 · ¡MARCHAR Postres!" to listOf("1 Flan") }, hojas.map { it.second to it.third })
    }

    /** La hoja que no salió sin internet es la misma cuando el platillo ya trae el id del SERVIDOR: no sale otra junto a la pendiente. */
    @Test
    fun `lo que no salio en la cola se vuelve a mandar una sola vez aunque ya haya sincronizado`() = runTest {
        var prendida = false
        hojasImpresas { if (prendida) ok(1, 1) else fallo(it) }
        val pendientes = libreta()
        val vm = buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan"))), provisional = true, comandasPendientes = pendientes)
        vm.marcharCourse("Postres")
        esperarAviso(vm, "No salió la comanda de: Cocina")

        prendida = true
        val despues = buildVm(items = listOf(yaEnLaCuenta("srv-1", "Flan", "sync:r1:0")), comandasPendientes = pendientes)
        esperarQueTermine(despues, "Postres")

        esperarAviso(despues, "¡Marchando Postres!")
        assertTrue("no queda otra hoja para el reloj", pendientes.pendientes.value.isEmpty())
    }

    /** La mesa se sincroniza mientras la hoja va en camino: la cuenta estrena id, pero sigue siendo la misma. */
    @Test
    fun `si la mesa sincroniza con la hoja en camino, otro toque no manda otra`() = runTest {
        val puerta = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { puerta.await(); ok(1, 1) }
        val vm = buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan"))), provisional = true)
        vm.marcharCourse("Postres")

        tableSession.promoteProvisional("local-1", "o1", "ORD-1", 2)
        vm.marcharCourse("Postres")

        assertEquals("Postres ya se está mandando a cocina", vm.actionMessage.value)
        puerta.complete(Unit)
    }

    /** La cuenta ya trae una parte de la ronda y la cola todavía la tiene completa: cada platillo sale una vez. */
    @Test
    fun `un platillo que esta en la cuenta y en la cola sale una sola vez`() = runTest {
        val hojas = hojasImpresas()
        val vm = buildVm(items = listOf(yaEnLaCuenta("srv-1", "Flan", "sync:r1:0")),
            rondas = mapOf("r1" to listOf(enCola("c1", "Flan"), enCola("c2", "Pay"))))
        assertEquals("la ronda incompleta sigue en la cola", 2, vm.queued.value.size)

        vm.marcharCourse("Postres")

        esperarAviso(vm, "¡Marchando Postres!")
        assertEquals(listOf("1 Flan", "1 Pay"), hojas.single().third.sorted())
        assertEquals(1, vm.porSincronizarDelTiempo("Postres").size)
    }

    private fun noSeMarcha(vm: TableOrderViewModel) {
        vm.marcharCourse("Postres")
        assertEquals("No hay productos en ese tiempo", vm.actionMessage.value)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `una ronda rechazada por el servidor no se marcha`() = runTest {
        noSeMarcha(buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan"))), estadoDeRondas = "REJECTED", provisional = true))
    }

    /** Otra caja lo anuló: el SERVIDOR confirmó la ronda y la cuenta recién leída ya no lo trae. */
    @Test
    fun `lo confirmado que la cuenta al dia ya no trae no se marcha`() = runTest {
        noSeMarcha(buildVm(items = listOf(linea("i1", "Taco")), rondas = mapOf("r1" to listOf(enCola("c1", "Flan"))), estadoDeRondas = "ACKED"))
    }

    /** La cuenta ya se leyó sin ese platillo; releerla (o perder el internet a media lectura) no lo revive. */
    @Test
    fun `lo anulado que la cuenta ya no trajo no revive mientras se vuelve a leer`() = runTest {
        var lecturas = 0
        val vm = buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan"))), estadoDeRondas = "ACKED", readOrder = {
            if (lecturas++ > 0) kotlinx.coroutines.awaitCancellation()
            Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = listOf(linea("i1", "Taco"))))
        })
        vm.loadCheck()
        // hz:cf2c4372:D1: al reabrir con una ronda ya confirmada se pide una lectura más; lo que importa es que hay una en camino.
        assertTrue("se está releyendo", lecturas >= 2)
        noSeMarcha(vm)

        // Sale al plano y reabre la mesa: el borrador todavía trae el platillo y la lectura sigue en camino.
        noSeMarcha(buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan"))), estadoDeRondas = "ACKED",
            readOrder = { kotlinx.coroutines.awaitCancellation() }))
    }

    @Test
    fun `lo que falta por enviar a cocina no se marcha`() = runTest {
        val vm = buildVm(provisional = true)
        vm.selectCourse("Postres")
        vm.addProductWithModifiers(Product(id = "p-flan", name = "Flan", priceValue = 80.0), 1, emptyList(), null)
        assertEquals(1, vm.pending.value.size)
        noSeMarcha(vm)
    }

    /** Ésos se liberan por producto en «Ver preparación y liberar». */
    @Test
    fun `los tiempos con preparacion por producto no salen por este camino`() = runTest {
        noSeMarcha(buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan", postres.copy(preparationVersion = 1)))), provisional = true))
    }

    /** hz:f9598584:D1: mandado sin internet, ese tiempo se libera por producto igual que si ya hubiera sincronizado. */
    @Test
    fun `un tiempo por sincronizar con preparacion por producto se libera por producto, se cuenta y se repite`() = runTest {
        val porProducto = postres.copy(preparationVersion = 1)
        val vm = buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan", porProducto))), provisional = true)

        assertTrue(vm.seLiberaPorProducto("Postres"))
        assertFalse("otro tiempo", vm.seLiberaPorProducto(null))
        assertEquals(1, vm.porSincronizarDelTiempo("Postres").size)
        vm.repeatCourse("Postres")
        assertEquals("1 producto repetido en Postres", vm.actionMessage.value)
        assertEquals(porProducto, vm.pending.value.single().item.serviceCourse)
    }

    /** Codex r1 #2: el platillo de antes no sale en la hoja de liberar; sin su «¡MARCHAR!» no había cómo pedirlo. */
    @Test
    fun `en un tiempo mezclado lo que no se libera por producto conserva su MARCHAR`() = runTest {
        val porProducto = postres.copy(preparationVersion = 1)
        val vm = buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan")), "r2" to listOf(enCola("c2", "Pastel", porProducto))), provisional = true)
        assertTrue(vm.seLiberaPorProducto("Postres"))
        assertTrue(vm.hayPorMarchar("Postres"))
        assertFalse(buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Pastel", porProducto))), provisional = true).hayPorMarchar("Postres"))
    }

    @Test
    fun `un tiempo sin preparacion por producto o de una ronda rechazada no se libera por producto`() = runTest {
        assertFalse(buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan"))), provisional = true).seLiberaPorProducto("Postres"))
        assertFalse(buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan", postres.copy(preparationVersion = 1)))),
            estadoDeRondas = "REJECTED", provisional = true).seLiberaPorProducto("Postres"))
    }

    /** El borrador de la otra cuenta no se pudo leer: en memoria siguen los platillos de la anterior. */
    @Test
    fun `lo por sincronizar de una cuenta no se marcha con el folio de otra`() = runTest {
        val borradores = borradoresNuevos()
        val vm = buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan"))), provisional = true, borradores = borradores)
        tableSession.start(tableSession.current()!!.copy(tableId = "t2", tableNumber = "8", orderId = "local-2", localOrderId = "local-2", orderNumber = "LOCAL-002"))
        assertEquals("siguen en memoria", 1, vm.queued.value.size)
        noSeMarcha(vm)
    }

    /**
     * hz:6e59ff68:D3: la ronda de A se confirmó y el MESERO cambió a la cuenta B antes de que A se releyera. Leer B no dice nada de lo
     * que A trae: al volver a A sin internet, el Flan sigue «Por sincronizar» y se marcha.
     */
    @Test
    fun `leer otra cuenta no saca de marchar lo por sincronizar de esta`() = runTest {
        hojasImpresas()
        var leer: suspend () -> Result<OrderDetail> = { kotlinx.coroutines.awaitCancellation() }
        val vm = buildVm(rondas = mapOf("r1" to listOf(enCola("c1", "Flan"))), estadoDeRondas = "ACKED", readOrder = { leer() })
        val cuentaA = tableSession.current()!!

        leer = { Result.success(OrderDetail(id = "o2", orderNumber = "ORD-2", items = listOf(linea("i2", "Agua")))) }
        tableSession.start(cuentaA.copy(orderId = "o2", orderNumber = "ORD-2"))
        vm.loadCheck()

        leer = { Result.failure(java.io.IOException("sin internet")) }
        tableSession.start(cuentaA)
        vm.loadCheck()

        assertEquals(1, vm.porSincronizarDelTiempo("Postres").size)
        vm.marcharCourse("Postres")
        esperarAviso(vm, "¡Marchando Postres!")
    }

    @Test
    fun `repetir un tiempo por sincronizar lo deja por enviar, sin la cortesia`() = runTest {
        val regalado = enCola("c1", "Flan").let { it.copy(item = it.item.copy(quantity = 2, itemNote = "sin nuez", isCortesia = true, cortesiaReason = "Cumpleaños",
            selectedModifiers = listOf(SelectedModifier("", "", "m1", "Cajeta", 500, note = "aparte")))) }
        val vm = buildVm(rondas = mapOf("r1" to listOf(regalado)), provisional = true)

        vm.repeatCourse("Postres")

        assertEquals("2 productos repetidos en Postres", vm.actionMessage.value)
        val copia = vm.pending.value.single().item
        assertEquals(listOf("Flan", 2, 8000, "sin nuez", "m1", 500, "aparte", postres), listOf(copia.name, copia.quantity, copia.unitPrice, copia.itemNote,
            copia.selectedModifiers.single().modifierId, copia.selectedModifiers.single().priceInCents, copia.selectedModifiers.single().note, copia.serviceCourse))
        assertFalse(copia.isCortesia)
        assertTrue("es otro renglón", copia.id != "c1")
    }

    @Test
    fun `repetir un combo por sincronizar pide elegirlo desde Combos`() = runTest {
        val pieza = enCola("c1", "Flan").let { it.copy(item = it.item.copy(promotionInstanceId = "i1", promotionGroupId = "g1", promotionName = "Menú del día")) }
        val vm = buildVm(rondas = mapOf("r1" to listOf(pieza)), provisional = true)

        vm.repeatCourse("Postres")

        assertTrue(vm.actionMessage.value.orEmpty().startsWith("Este tiempo incluye un combo"))
        assertTrue(vm.pending.value.isEmpty())
    }

    // MARK: - Por kilo (hz:a9657299:D1)

    /** Dos arracheras de distinto peso y dos del mismo: cocina tiene que saber cuánto servir de cada una. */
    private val porKilo = listOf(0.850, 0.500, 0.850).mapIndexed { i, kg ->
        linea("k$i", "Arrachera", "Postres").copy(productId = "arrachera", weightQuantity = kg)
    }

    @Test
    fun `P1 reimprimir dice los kilos y no junta pesos distintos`() = runTest {
        val hojas = hojasImpresas()
        buildVm(items = porKilo).reprintComandas()
        assertEquals(listOf("2 Arrachera (0.850 kg)", "1 Arrachera (0.500 kg)"), hojas.single().third)
    }

    @Test
    fun `P1 marchar dice los kilos de lo que ya esta en la cuenta y de lo que sigue por sincronizar`() = runTest {
        val hojas = hojasImpresas()
        val pesada = enCola("c1", "Arrachera").let { it.copy(item = it.item.copy(weightKg = 0.320)) }
        val vm = buildVm(items = porKilo.take(2), rondas = mapOf("r1" to listOf(pesada)))
        vm.marcharCourse("Postres")
        esperarAviso(vm, "¡Marchando Postres!")
        assertEquals(listOf("1 Arrachera (0.850 kg)", "1 Arrachera (0.500 kg)", "1 Arrachera (0.320 kg)"), hojas.single().third)
    }

    // MARK: - Nada que reimprimir

    @Test
    fun `sin articulos enviados no se llama a la impresora`() = runTest {
        // Líneas de importe libre (productId null) no se pueden rutear.
        val vm = buildVm(items = listOf(OrderDetailItem(id = "i1", productId = null, productName = "Varios")))
        vm.reprintComandas()

        assertEquals("No hay productos enviados para reimprimir", vm.actionMessage.value)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    // MARK: - El spinner no se queda prendido

    @Test
    fun `isReprinting vuelve a false aunque no se imprima nada`() = runTest {
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = errorRealDeLaT3)

        val vm = buildVm()
        vm.reprintComandas()

        assertFalse("un fallo no puede dejar el botón bloqueado", vm.isReprinting.value)
    }

    // MARK: - I4 (revisión de conjunto, Fase 3 del diseñador de tickets): la pre-cuenta y la cortesía

    private val impresoraRecibos = SavedPrinter(
        id = "pr-recibo",
        name = "Recibos",
        connectionType = "wifi",
        address = "192.168.1.60",
        port = 9100,
        roles = listOf(PrinterRole.RECEIPT.value),
    )

    private fun cuentaConCargoYExtra() = OrderDetail(
        id = "o1",
        orderNumber = "ORD-1",
        subtotal = 170.0,
        serviceChargeAmount = 17.0,
        total = 187.0,
        items = listOf(
            linea("cafe-1", "Café Mesas C2").copy(unitPrice = 80.0, total = 80.0),
            linea("cafe-2", "Café Mesas C2").copy(
                unitPrice = 80.0,
                total = 90.0,
                modifiers = listOf(OrderDetailModifier(name = "Extra Mesas C2", price = 10.0)),
            ),
        ),
    )

    @Test
    fun `precuenta conserva subtotal de productos sin sumar el cargo`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.RECEIPT) } returns impresoraRecibos
        val impreso = slot<ReceiptData>()
        coEvery { printerService.printReceipt(capture(impreso), any()) } returns Unit

        buildVm(order = cuentaConCargoYExtra()).printPreBill()

        assertEquals(17000, impreso.captured.subtotal)
        assertEquals(18700, impreso.captured.total)
        assertNull(impreso.captured.discountAmount)
    }

    // D3, 19-oct: la pre-cuenta salía sin «Nota: sin aceite» aunque la cuenta la mostraba y el ticket del cobro la imprime.
    @Test
    fun `precuenta lleva la nota del articulo como el ticket del cobro`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.RECEIPT) } returns impresoraRecibos
        val impreso = slot<ReceiptData>()
        coEvery { printerService.printReceipt(capture(impreso), any()) } returns Unit
        val cuenta = cuentaConCargoYExtra()
        val conNota = cuenta.copy(items = listOf(cuenta.items[0].copy(notes = "sin aceite"), cuenta.items[1].copy(notes = "  ")))

        buildVm(order = conNota).printPreBill()

        assertEquals(listOf("sin aceite", null), impreso.captured.items.map { it.note })
    }

    @Test
    fun `precuenta entrega el cargo separado al impresor`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.RECEIPT) } returns impresoraRecibos
        val impreso = slot<ReceiptData>()
        coEvery { printerService.printReceipt(capture(impreso), any()) } returns Unit

        buildVm(order = cuentaConCargoYExtra()).printPreBill()

        assertEquals(1700, impreso.captured.serviceChargeAmount)
        assertEquals(18700, impreso.captured.total)
    }

    @Test
    fun `precuenta conserva el nombre del extra sin volver a sumarlo`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.RECEIPT) } returns impresoraRecibos
        val impreso = slot<ReceiptData>()
        coEvery { printerService.printReceipt(capture(impreso), any()) } returns Unit

        buildVm(order = cuentaConCargoYExtra()).printPreBill()

        assertEquals(listOf("Extra Mesas C2"), impreso.captured.items[1].modifiers)
        assertEquals(9000, impreso.captured.items[1].totalPrice)
        assertEquals(18700, impreso.captured.total)
    }

    @Test
    fun `precuenta conserva descuento del servidor sin recalcular el total`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.RECEIPT) } returns impresoraRecibos
        val impreso = slot<ReceiptData>()
        coEvery { printerService.printReceipt(capture(impreso), any()) } returns Unit

        buildVm(order = cuentaConCargoYExtra().copy(discountAmount = 10.0, total = 177.0)).printPreBill()

        assertEquals(1000, impreso.captured.discountAmount)
        assertEquals(17000, impreso.captured.subtotal)
        assertEquals(1700, impreso.captured.serviceChargeAmount)
        assertEquals(17700, impreso.captured.total)
    }

    /**
     * iOS ya manda `isCortesia` en la pre-cuenta (`TableOrderViewModel.swift:1253-1275`); Android
     * no lo mandaba, así que un artículo de cortesía imprimía su PRECIO en la pre-cuenta de la
     * mesa mientras el iPad, para la MISMA cuenta, imprimía «CORTESÍA» (revisión de conjunto, I4).
     */
    @Test
    fun `P1 la pre-cuenta marca el articulo de cortesia — antes imprimia su precio, distinto del iPad`() = runTest {
        every { printerService.getDefaultPrinter(PrinterRole.RECEIPT) } returns impresoraRecibos
        val impreso = slot<ReceiptData>()
        coEvery { printerService.printReceipt(capture(impreso), any()) } returns Unit

        val cortesia = linea("i-cortesia", "Café de cortesía").copy(isCortesia = true)
        val vm = buildVm(items = listOf(cortesia))
        vm.printPreBill()

        assertTrue(
            "la pre-cuenta debe marcar el producto como cortesía, igual que la del iPad para la misma cuenta",
            impreso.captured.items.single().isCortesia,
        )
    }
    private fun product4Panel(kind: String, readOrder: (suspend () -> Result<OrderDetail>)? = null): Pair<TableOrderViewModel, io.mockk.CapturingSlot<ReceiptData>> {
        every { printerService.getDefaultPrinter(PrinterRole.RECEIPT) } returns impresoraRecibos
        val captured = slot<ReceiptData>()
        coEvery { printerService.printReceipt(capture(captured), any()) } returns Unit
        val order = PreCuentaProducto4Fixtures.order(kind)
        return buildVm(order = order, initialTotalCents = kotlin.math.round(order.total * 100).toInt(), readOrder = readOrder) to captured
    }

    @Test fun `P4 detalle transporta IVA agregado16 sin recalcular total116`() = runTest {
        val (panel, receipt) = product4Panel("taxAdded")
        panel.printPreBill()
        assertTrue("Debe imprimirse el recibo real del VM", receipt.isCaptured)
        assertEquals(1600, receipt.captured.taxAmount)
        assertEquals(11600, receipt.captured.total)
        val text = PreCuentaProducto4Fixtures.text(receipt.captured)
        PreCuentaProducto4Fixtures.amount(text, "IVA agregado:", "$16.00")
        assertFalse(text.contains("IVA incluido cuando aplica"))
    }

    @Test fun `P4 detalle no agrega IVA cuando el servidor declara agregado0`() = runTest {
        val (panel, receipt) = product4Panel("taxIncluded")
        panel.printPreBill()
        assertTrue("Debe imprimirse el recibo real del VM", receipt.isCaptured)
        assertEquals(0, receipt.captured.taxAmount)
        assertEquals(10000, receipt.captured.total)
        val text = PreCuentaProducto4Fixtures.text(receipt.captured)
        assertFalse(text.contains("IVA agregado:"))
        assertTrue(text.contains("IVA incluido cuando aplica"))
    }

    @Test fun `P4 detalle imprime abono50 propina10 con snapshot197 pagado60 porpagar137`() = runTest {
        val (panel, receipt) = product4Panel("partialTip")
        panel.printPreBill()
        assertTrue("Cuenta abierta con snapshot de saldo sí imprime", receipt.isCaptured)
        assertEquals(17000, receipt.captured.subtotal)
        assertEquals(1700, receipt.captured.serviceChargeAmount)
        assertEquals(19700, receipt.captured.total)
        assertEquals(1000, receipt.captured.tipAmount)
        assertEquals(13700, panel.payableTotalCents)
        val text = PreCuentaProducto4Fixtures.text(receipt.captured)
        PreCuentaProducto4Fixtures.amount(text, "Ya pagado", "$60.00")
        PreCuentaProducto4Fixtures.amount(text, "Por pagar", "$137.00")
        val withoutTotals = PreCuentaProducto4Fixtures.text(receipt.captured, listOf(com.avoqado.pos.printing.receiptlayout.ReceiptBlock.OrderInfo(showOrderType = false)))
        PreCuentaProducto4Fixtures.amount(withoutTotals, "Ya pagado", "$60.00")
        PreCuentaProducto4Fixtures.amount(withoutTotals, "Por pagar", "$137.00")
    }

    @Test fun `P4 detalle imprime abono50 sin propina con snapshot187 pagado50 porpagar137`() = runTest {
        val (panel, receipt) = product4Panel("partialNoTip")
        panel.printPreBill()
        assertTrue("Cuenta abierta con snapshot de saldo sí imprime", receipt.isCaptured)
        assertEquals(17000, receipt.captured.subtotal)
        assertEquals(1700, receipt.captured.serviceChargeAmount)
        assertEquals(18700, receipt.captured.total)
        assertNull(receipt.captured.tipAmount)
        assertEquals(13700, panel.payableTotalCents)
        val text = PreCuentaProducto4Fixtures.text(receipt.captured)
        PreCuentaProducto4Fixtures.amount(text, "Ya pagado", "$50.00")
        PreCuentaProducto4Fixtures.amount(text, "Por pagar", "$137.00")
        val withoutTotals = PreCuentaProducto4Fixtures.text(receipt.captured, listOf(com.avoqado.pos.printing.receiptlayout.ReceiptBlock.OrderInfo(showOrderType = false)))
        PreCuentaProducto4Fixtures.amount(withoutTotals, "Ya pagado", "$50.00")
        PreCuentaProducto4Fixtures.amount(withoutTotals, "Por pagar", "$137.00")
    }

    @Test fun `P4 detalle descuento legacy125 aplica100 y conserva cargo10 y total10`() = runTest {
        val (panel, receipt) = product4Panel("cappedDiscount")
        panel.printPreBill()
        assertTrue(receipt.isCaptured)
        assertEquals(10000, receipt.captured.subtotal)
        assertEquals(10000, receipt.captured.discountAmount)
        assertEquals(1000, receipt.captured.serviceChargeAmount)
        assertEquals(1000, receipt.captured.total)

    }

    // 19-oct (founder «si asi»): la pantalla decía «Total $137» con un abono sin decir cuánto se pagó. Muestra los mismos números
    // que la pre-cuenta en papel: Total, Ya pagado y Por pagar, y Por pagar sigue siendo exactamente `payableTotalCents`.
    @Test fun `saldo en pantalla con abono y propina = total197 pagado60 porpagar137, igual que el papel`() = runTest {
        val (panel, _) = product4Panel("partialTip")
        assertEquals(TableOrderViewModel.SaldoDeMesa(totalCents = 19700, pagadoCents = 6000, porPagarCents = 13700), panel.saldoDeMesa)
        assertEquals(panel.saldoDeMesa.porPagarCents, panel.payableTotalCents)
    }

    @Test fun `saldo en pantalla sin abonos = total sin Ya pagado`() = runTest {
        val (panel, _) = product4Panel("base")
        assertEquals(TableOrderViewModel.SaldoDeMesa(totalCents = 18700, pagadoCents = 0, porPagarCents = 18700), panel.saldoDeMesa)
    }

    // Codex r1: sin el saldo del servidor la cuenta a mano resta la propina (127 en vez de 137). La pantalla no lo afirma.
    @Test fun `saldo en pantalla sin snapshot del servidor con abonos queda por confirmar y el cobro no cambia`() = runTest {
        val (panel, _) = product4Panel("noSnapshot")
        assertFalse(panel.saldoDeMesa.confirmado)
        assertEquals(panel.payableTotalCents, panel.saldoDeMesa.porPagarCents)
    }

    // Codex r1: con sobrepago el servidor deja el restante en 0; lo sin mandar lo cubre el excedente y las filas cuadran.
    @Test fun `con sobrepago lo sin mandar no aparece como deuda y las filas cuadran`() {
        val sobrepago = TableOrderViewModel.SaldoDeMesa(totalCents = 10000, pagadoCents = 15000, porPagarCents = 0)
        assertEquals(TableOrderViewModel.SaldoDeMesa(15000, 15000, 0), sobrepago.conSinMandar(5000))
        assertEquals(TableOrderViewModel.SaldoDeMesa(18000, 15000, 3000), sobrepago.conSinMandar(8000))
        val normal = TableOrderViewModel.SaldoDeMesa(totalCents = 19700, pagadoCents = 6000, porPagarCents = 13700)
        assertEquals(TableOrderViewModel.SaldoDeMesa(24700, 6000, 18700), normal.conSinMandar(5000))
    }

    @Test fun `saldo en pantalla tras devolucion completa no inventa deuda`() = runTest {
        val (panel, _) = product4Panel("refundZero")
        assertEquals(0, panel.saldoDeMesa.porPagarCents)
    }

    @Test fun `P4 detalle getter usa restante137 del snapshot legacy y no127`() = runTest {
        val (panel, _) = product4Panel("partialTip")
        assertEquals(13700, panel.payableTotalCents)

    }

    @Test fun `P4 detalle REFUND completado no reabre deuda con snapshot restante0`() = runTest {
        val (panel, _) = product4Panel("refundZero")
        assertEquals(0, panel.payableTotalCents)

    }

    @Test fun `P4 detalle con abono completado sin snapshot sigue sin imprimir`() = runTest {
        val (panel, receipt) = product4Panel("noSnapshot")
        panel.printPreBill()
        assertFalse(receipt.isCaptured)
        assertTrue(panel.blockedNotice.value != null || panel.actionMessage.value != null)

    }

    @Test fun `P4 detalle cache fresco no imprime cuando el GET nuevo falla sin red`() = runTest {
        var response = Result.success(PreCuentaProducto4Fixtures.order("base"))
        var reads = 0
        val (panel, receipt) = product4Panel("base") { reads++; response }
        assertTrue(panel.chequeAlDia.value)
        response = Result.failure(java.io.IOException("sin red"))
        panel.printPreBill()
        assertEquals("La impresión debe intentar otro GET", 2, reads)
        assertFalse(receipt.isCaptured)
        val message = panel.blockedNotice.value ?: panel.actionMessage.value.orEmpty()
        assertTrue("Debe explicar el bloqueo de lectura: $message", message.contains("conex", true) || message.contains("servidor", true) || message.contains("actualiz", true))

    }

    @Test fun `P4 detalle cache187 imprime207 del GET posterior sin pendientes`() = runTest {
        var response = Result.success(PreCuentaProducto4Fixtures.order("base"))
        var reads = 0
        val (panel, receipt) = product4Panel("base") { reads++; response }
        assertEquals(187.0, panel.check.value!!.total, 0.0)
        response = Result.success(PreCuentaProducto4Fixtures.order("updated"))
        panel.printPreBill()
        assertEquals(2, reads)
        assertTrue(receipt.isCaptured)
        assertEquals(19000, receipt.captured.subtotal)
        assertEquals(20700, receipt.captured.total)

    }

    @Test fun `P4 detalle cache PENDING rechaza GET fresco CANCELLED y COMPLETED`() = runTest {
        for (kind in listOf("terminalDeleted", "terminalCancelled", "terminalCompleted")) {
            var response = Result.success(PreCuentaProducto4Fixtures.order("base"))
            val (panel, receipt) = product4Panel("base") { response }
            assertEquals("PENDING", panel.check.value!!.status)
            response = Result.success(PreCuentaProducto4Fixtures.order(kind))
            panel.printPreBill()
            assertFalse("Estado terminal leído del servidor no imprime: $kind", receipt.isCaptured)
            assertTrue(panel.blockedNotice.value != null || panel.actionMessage.value != null)
        }

    }

    @Test fun `P4 detalle mantiene marca fija cuando showOrderType es false`() = runTest {
        val (panel, receipt) = product4Panel("base")
        panel.printPreBill()
        assertTrue(receipt.isCaptured)
        val text = PreCuentaProducto4Fixtures.text(receipt.captured, listOf(com.avoqado.pos.printing.receiptlayout.ReceiptBlock.OrderInfo(showOrderType = false)))
        assertTrue(text.contains("PRECUENTA"))
        assertTrue(text.contains("NO ACREDITA PAGO"))
    }

    @Test fun `P4 detalle mantiene marca fija aunque Interpreter reciba bloques vacios`() = runTest {
        val (panel, receipt) = product4Panel("base")
        panel.printPreBill()
        assertTrue(receipt.isCaptured)
        val text = PreCuentaProducto4Fixtures.text(receipt.captured, emptyList())
        assertTrue(text.contains("PRECUENTA"))
        assertTrue(text.contains("NO ACREDITA PAGO"))
    }

}

/** Literal server inputs; the production DTO decoder intentionally ignores currently unknown fields. */
internal object PreCuentaProducto4Fixtures {
    private val wire = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    fun order(kind: String): OrderDetail = wire.decodeFromString<com.avoqado.pos.tables.data.OrderDetailResponse>(body(kind)).order!!
    fun body(kind: String): String = when (kind) {
        "base" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"PENDING","paymentStatus":"PENDING","subtotal":170,"discountAmount":0,"serviceChargeAmount":17,"taxAmount":0,"addedTaxAmount":0,"tipAmount":0,"total":187,"payments":[],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":170,"total":170,"modifiers":[],"isCortesia":false}],"preBillBalance":{"orderTotalCents":18700,"totalPaidCents":0,"remainingBalanceCents":18700,"tipAmountCents":0}}}"""
        "taxAdded" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"PENDING","paymentStatus":"PENDING","subtotal":100,"discountAmount":0,"serviceChargeAmount":0,"taxAmount":16,"addedTaxAmount":16,"tipAmount":0,"total":116,"payments":[],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":100,"total":100,"modifiers":[],"isCortesia":false}],"preBillBalance":{"orderTotalCents":11600,"totalPaidCents":0,"remainingBalanceCents":11600,"tipAmountCents":0}}}"""
        "taxIncluded" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"PENDING","paymentStatus":"PENDING","subtotal":100,"discountAmount":0,"serviceChargeAmount":0,"taxAmount":16,"addedTaxAmount":0,"tipAmount":0,"total":100,"payments":[],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":100,"total":100,"modifiers":[],"isCortesia":false}],"preBillBalance":{"orderTotalCents":10000,"totalPaidCents":0,"remainingBalanceCents":10000,"tipAmountCents":0}}}"""
        "partialTip" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"PENDING","paymentStatus":"PARTIAL","subtotal":170,"discountAmount":0,"serviceChargeAmount":17,"taxAmount":0,"addedTaxAmount":0,"tipAmount":0,"total":187,"payments":[{"id":"pay50","status":"COMPLETED","amount":50,"tipAmount":10}],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":170,"total":170,"modifiers":[],"isCortesia":false}],"preBillBalance":{"orderTotalCents":19700,"totalPaidCents":6000,"remainingBalanceCents":13700,"tipAmountCents":1000}}}"""
        "partialNoTip" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"PENDING","paymentStatus":"PARTIAL","subtotal":170,"discountAmount":0,"serviceChargeAmount":17,"taxAmount":0,"addedTaxAmount":0,"tipAmount":0,"total":187,"payments":[{"id":"pay50","status":"COMPLETED","amount":50,"tipAmount":0}],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":170,"total":170,"modifiers":[],"isCortesia":false}],"preBillBalance":{"orderTotalCents":18700,"totalPaidCents":5000,"remainingBalanceCents":13700,"tipAmountCents":0}}}"""
        "noSnapshot" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"PENDING","paymentStatus":"PARTIAL","subtotal":170,"discountAmount":0,"serviceChargeAmount":17,"taxAmount":0,"addedTaxAmount":0,"tipAmount":0,"total":187,"payments":[{"id":"pay50","status":"COMPLETED","amount":50,"tipAmount":10}],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":170,"total":170,"modifiers":[],"isCortesia":false}]}}"""
        "refundZero" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"COMPLETED","paymentStatus":"PAID","subtotal":170,"discountAmount":0,"serviceChargeAmount":17,"taxAmount":0,"addedTaxAmount":0,"tipAmount":0,"total":187,"payments":[{"id":"paid187","status":"COMPLETED","amount":187,"tipAmount":0},{"id":"refund187","status":"COMPLETED","amount":-187,"tipAmount":0}],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":170,"total":170,"modifiers":[],"isCortesia":false}],"preBillBalance":{"orderTotalCents":18700,"totalPaidCents":18700,"remainingBalanceCents":0,"tipAmountCents":0},"refundState":"FULL"}}"""
        "updated" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":10,"status":"PENDING","paymentStatus":"PENDING","subtotal":190,"discountAmount":0,"serviceChargeAmount":17,"taxAmount":0,"addedTaxAmount":0,"tipAmount":0,"total":207,"payments":[],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":190,"total":190,"modifiers":[],"isCortesia":false}],"preBillBalance":{"orderTotalCents":20700,"totalPaidCents":0,"remainingBalanceCents":20700,"tipAmountCents":0}}}"""
        "cappedDiscount" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"PENDING","paymentStatus":"PENDING","subtotal":100,"discountAmount":125,"serviceChargeAmount":10,"taxAmount":0,"addedTaxAmount":0,"tipAmount":0,"total":10,"payments":[],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":100,"total":100,"modifiers":[],"isCortesia":false}],"preBillBalance":{"orderTotalCents":1000,"totalPaidCents":0,"remainingBalanceCents":1000,"tipAmountCents":0}}}"""
        "terminalDeleted" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"DELETED","paymentStatus":"PENDING","subtotal":170,"discountAmount":0,"serviceChargeAmount":17,"taxAmount":0,"addedTaxAmount":0,"tipAmount":0,"total":187,"payments":[],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":170,"total":170,"modifiers":[],"isCortesia":false}],"preBillBalance":{"orderTotalCents":18700,"totalPaidCents":0,"remainingBalanceCents":18700,"tipAmountCents":0}}}"""
        "terminalCancelled" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"CANCELLED","paymentStatus":"PENDING","subtotal":170,"discountAmount":0,"serviceChargeAmount":17,"taxAmount":0,"addedTaxAmount":0,"tipAmount":0,"total":187,"payments":[],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":170,"total":170,"modifiers":[],"isCortesia":false}]}}"""
        "terminalCompleted" -> """{"success":true,"order":{"id":"o1","orderNumber":"ORD-P4","version":9,"status":"COMPLETED","paymentStatus":"PAID","subtotal":170,"discountAmount":0,"serviceChargeAmount":17,"taxAmount":0,"addedTaxAmount":0,"tipAmount":0,"total":187,"payments":[],"items":[{"id":"coffee","productId":"coffee","productName":"Cafe base","quantity":1,"unitPrice":170,"total":170,"modifiers":[],"isCortesia":false}]}}"""
        else -> error("Fixture desconocida: $kind")
    }
    fun text(receipt: ReceiptData, blocks: List<com.avoqado.pos.printing.receiptlayout.ReceiptBlock> = listOf(
        com.avoqado.pos.printing.receiptlayout.ReceiptBlock.OrderInfo(),
        com.avoqado.pos.printing.receiptlayout.ReceiptBlock.Totals(),
    )): String {
        val input = com.avoqado.pos.printing.receiptlayout.ReceiptInputMapper.map(receipt, null, false, "America/Mexico_City", null)
        return com.avoqado.pos.printing.receiptlayout.ReceiptLayoutInterpreter.interpret(blocks, input, 48)
            .filterIsInstance<com.avoqado.pos.printing.receiptlayout.LogicalLine.Text>().joinToString("\n") { it.text }
    }
    fun amount(text: String, label: String, value: String) {
        org.junit.Assert.assertTrue("Falta $label $value: $text", Regex(Regex.escape(label) + "[^\r\n]*" + Regex.escape(value), RegexOption.IGNORE_CASE).containsMatchIn(text))
    }
}
