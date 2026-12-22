package com.avoqado.pos.tables.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Modifier
import com.avoqado.pos.pos.data.model.ModifierGroupData
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductModifierGroupEntry
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.tables.data.AddOrderItemRequest
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.UpdatedOrder
import com.avoqado.pos.tables.data.buildTableRoundRequests
import com.avoqado.pos.tables.data.pedidosDeLaRonda
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 🔴 DINERO — hz:a9657299:D1: vender por kilo en una mesa. Antes, tocar la arrachera la agregaba como «1 pieza» y el SERVIDOR rechazaba
 * la ronda entera porque le faltaban los kilos.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VenderPorKiloEnLaMesaTest {

    @get:Rule
    val main = MainDispatcherRule()

    @get:Rule
    val carpeta = TemporaryFolder()

    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val syncOutbox = mockk<SyncOutbox>(relaxed = true)
    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val tableSession = TableSession()
    private val acuses = MutableSharedFlow<SyncAck>()
    private val encoladas = mutableListOf<JsonObject>()
    private val enviadas = mutableListOf<List<AddOrderItemRequest>>()

    private val arrachera = Product(id = "arrachera", name = "Arrachera", priceValue = 420.0, categoryId = "carnes", soldByWeight = true, catalogAt = LAS_6)
    private val cafe = Product(id = "cafe", name = "Café", priceValue = 45.0, catalogAt = LAS_6)
    private val catalogo = mutableMapOf("arrachera" to arrachera, "cafe" to cafe)

    private fun borrador() = TableRoundDraftStore(carpeta.root)

    private fun vm(draftStore: TableRoundDraftStore? = null, sinRed: Boolean = false): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        coEvery { repository.addRound(any(), any(), capture(enviadas), any()) } answers {
            if (sinRed) Result.failure(IOException("sin red")) else Result.success(UpdatedOrder(id = "o1", version = 4))
        }
        every { syncOutbox.acks } returns acuses
        every { syncOutbox.pendingCount } returns MutableStateFlow(0)
        coEvery { syncOutbox.enqueue(any(), any(), capture(encoladas), any(), any(), any()) } answers { arg(3) }
        every { productsRepository.getProduct(any()) } answers { catalogo[firstArg<String>()] }
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.sinRespuesta } returns MutableStateFlow(false)
        val printConfig = mockk<PrintConfigRepository>(relaxed = true)
        every { printConfig.getCurrentConfig() } returns PrintConfig()
        tableSession.start(
            TableSession.Active(
                tableId = "t1", tableNumber = "5", areaName = null, orderId = "o1", orderNumber = "ORD-1",
                version = 3, totalCents = 0, mode = TableSession.Mode.ORDERING,
            ),
        )
        return TableOrderViewModel(
            repository = repository, tableSession = tableSession, printConfigRepository = printConfig,
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true),
            secureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "venue-1" },
            syncOutbox = syncOutbox, productsRepository = productsRepository, connectivityMonitor = connectivity,
            timeEntryRepository = mockk(relaxed = true), comandaDispatcher = mockk(relaxed = true),
            comandasPendientesStore = mockk(relaxed = true), draftStore = draftStore,
        )
    }

    /** Lo que hace la ventana «Peso»: agrega y se cierra. */
    private fun TableOrderViewModel.pesar(kg: Double) {
        val apertura = porPesar.value.first().captura.apertura
        agregarPesada(apertura, kg)
        cerrarPesada(apertura)
    }

    private fun TableOrderViewModel.renglones() = pending.value.map { Triple(it.item.name, it.item.weightKg, it.item.totalPrice) }

    /** Lo que leería cocina de esos renglones. */
    private fun comanda(lineas: List<PendingLine>) = pedidosDeLaRonda(lineas, "ronda", "5", null).flatMap { pedido ->
        PrintRoutingMapper.rutear(pedido.lines, PrintConfig(), omitirSinComanda = true).plans.flatMap { it.lines }.map { "${it.quantity} ${it.productName}" }
    }

    private fun JsonObject.renglonesDelIntent() = getValue("items").jsonArray.map { it.jsonObject }

    // MARK: - Capturar

    @Test
    fun `P1 dos pesadas en la misma ronda son dos renglones, con su importe, su peticion y su comanda`() = runTest {
        val vm = vm()
        vm.pedirPeso(arrachera); vm.pesar(0.850)
        vm.pedirPeso(arrachera); vm.pesar(0.500)

        assertEquals(listOf(Triple("Arrachera", 0.85, 35700), Triple("Arrachera", 0.5, 21000)), vm.renglones())
        assertEquals("sin mandar", 56700, vm.pendingTotalCents)
        assertEquals("la categoría decide su impresora", listOf("carnes", "carnes"), vm.pending.value.map { it.item.categoryId })
        assertEquals(listOf("1 Arrachera (0.850 kg)", "1 Arrachera (0.500 kg)"), comanda(vm.pending.value))

        vm.sendRound()
        advanceUntilIdle()

        assertEquals("Ronda enviada a cocina — Mesa 5", vm.actionMessage.value)
        val enLinea = enviadas.single().map { Json.encodeToJsonElement(it).jsonObject }
        // La red de seguridad lleva lo MISMO: si la respuesta se pierde, el reenvío cobra igual.
        for (renglones in listOf(enLinea, encoladas.single().renglonesDelIntent())) {
            assertEquals(listOf(0.85 to 1, 0.5 to 1), renglones.map { it.getValue("weightQuantity").jsonPrimitive.double to it.getValue("quantity").jsonPrimitive.int })
            assertEquals("el precio que se vio es POR KILO", listOf(42000, 42000), renglones.map { it.getValue("displayedUnitPrice").jsonPrimitive.int })
        }
    }

    @Test
    fun `el mismo peso dos veces son dos renglones y cocina lee 2 de ese peso`() = runTest {
        val vm = vm()
        repeat(2) { vm.pedirPeso(arrachera); vm.pesar(0.850) }
        assertEquals(2, vm.pending.value.size)
        assertEquals(listOf(1, 1), vm.pending.value.map { it.item.quantity })
        assertEquals(listOf("2 Arrachera (0.850 kg)"), comanda(vm.pending.value))
    }

    @Test
    fun `P1 el importe se redondea al centavo como el SERVIDOR`() = runTest {
        val vm = vm()
        vm.addProductByWeight(arrachera, 0.435)
        vm.addProductByWeight(arrachera.copy(priceValue = 100.20), 0.125) // 12.525 → 12.53
        vm.addProductByWeight(arrachera, 0.4354) // a 3 decimales, lo mismo que guarda el SERVIDOR
        assertEquals(listOf(18270, 1253, 18270), vm.pending.value.map { it.item.totalPrice })
        assertEquals(0.435, vm.pending.value.last().item.weightKg!!, 0.0)
        // Fuera de lo que acepta el SERVIDOR (0.001–99.999 kg) no entra.
        listOf(0.0, -1.0, 0.0004, 100.0).forEach { vm.addProductByWeight(arrachera, it) }
        assertEquals(3, vm.pending.value.size)
    }

    @Test
    fun `P1 un producto por kilo nunca entra sin kilos por ningun camino, tampoco con extras`() = runTest {
        val vm = vm()
        vm.addProduct(arrachera)
        assertTrue(vm.pending.value.isEmpty())
        assertEquals("pide el peso", "arrachera", vm.porPesar.value.single().captura.product.id)
        vm.cerrarPesada(vm.porPesar.value.single().captura.apertura)

        val conExtras = arrachera.copy(modifierGroups = listOf(ProductModifierGroupEntry(group = ModifierGroupData("g", "Término", modifiers = listOf(Modifier("m", "Medio", 0.0))))))
        vm.addProductWithModifiers(conExtras, 2, emptyList(), "sin sal")
        assertTrue(vm.pending.value.isEmpty())
        assertEquals(1, vm.porPesar.value.size)
    }

    @Test
    fun `agotado avisa y no bloquea, y la cantidad de un renglon pesado se queda en 1`() = runTest {
        val vm = vm()
        vm.pedirPeso(arrachera.copy(trackInventory = true, availableQuantity = 0)); vm.pesar(0.850)
        assertTrue(vm.actionMessage.value.orEmpty().contains("Arrachera"))
        val id = vm.pending.value.single().item.id
        vm.updatePendingQuantity(id, 2)
        assertEquals(1 to 35700, vm.pending.value.single().item.let { it.quantity to it.totalPrice })
        // Quitarlo sí se puede.
        vm.updatePendingQuantity(id, 0)
        assertTrue(vm.pending.value.isEmpty())
    }

    @Test
    fun `el peso cae en el tiempo elegido`() = runTest {
        val vm = vm()
        vm.selectCourse("Postres")
        vm.pedirPeso(arrachera); vm.pesar(0.850)
        val renglon = vm.pending.value.single()
        assertEquals("Postres", renglon.course)
        assertEquals("Postres", renglon.item.serviceCourse?.label)
        assertEquals(LAS_6, renglon.item.catalogAt)
    }

    // MARK: - La ventana es de SU cuenta

    @Test
    fun `P1 cambiar de cuenta cierra la captura y su peso no entra en la otra`() = runTest {
        val vm = vm()
        vm.pedirPeso(arrachera)
        val vieja = vm.porPesar.value.single().captura.apertura

        vm.switchToCheck(OpenCheckSummary(id = "o2", orderNumber = "ORD-2"))

        assertTrue(vm.porPesar.value.isEmpty())
        vm.agregarPesada(vieja, 0.850)
        assertTrue(vm.pending.value.isEmpty())
    }

    @Test
    fun `P1 con la cuenta cerrada o con otra persona la captura se quita y no agrega`() = runTest {
        val vm = vm()
        vm.pedirPeso(arrachera)
        val vieja = vm.porPesar.value.single().captura.apertura
        tableSession.clear()
        assertTrue(vm.porPesar.value.isEmpty())
        vm.agregarPesada(vieja, 0.850)
        vm.addProductByWeight(arrachera, 0.850)
        assertTrue(vm.pending.value.isEmpty())
        assertEquals(CUENTA_CERRADA, vm.blockedNotice.value)
    }

    @Test
    fun `P1 mientras se envia no agrega - lo dice y pide el peso otra vez`() = runTest {
        val vm = vm()
        val respuesta = CompletableDeferred<Result<UpdatedOrder>>()
        coEvery { repository.addRound(any(), any(), any(), any()) } coAnswers { respuesta.await() }
        vm.addProduct(cafe)
        vm.sendRound()
        runCurrent() // sin adelantar el reloj: la ronda sigue esperando al SERVIDOR
        assertTrue(vm.isSending.value)

        vm.pedirPeso(arrachera)
        val primera = vm.porPesar.value.single().captura.apertura
        vm.pesar(0.850)

        assertEquals("sólo la ronda en vuelo", listOf("Café"), vm.pending.value.map { it.item.name })
        assertEquals("La ronda se está enviando. Pesa otra vez «Arrachera» en un momento.", vm.actionMessage.value)
        assertTrue("es una captura nueva, vacía", vm.porPesar.value.single().captura.apertura != primera)

        respuesta.complete(Result.success(UpdatedOrder(id = "o1", version = 4)))
        advanceUntilIdle()
        vm.pesar(0.850)
        assertEquals(listOf(Triple("Arrachera", 0.85, 35700)), vm.renglones())
        assertTrue(vm.porPesar.value.isEmpty())
    }

    @Test
    fun `un toque doble abre una sola captura y la de antes ya no agrega`() = runTest {
        val vm = vm()
        vm.pedirPeso(arrachera); vm.pedirPeso(arrachera)
        val apertura = vm.porPesar.value.single().captura.apertura
        vm.pesar(0.850)
        vm.agregarPesada(apertura, 0.850)
        assertEquals(1, vm.pending.value.size)
    }

    // MARK: - Lo que viaja

    @Test
    fun `P1 una ronda sin peso viaja byte a byte como antes, tambien por Retrofit`() {
        val items = listOf(CartItem(id = "a", type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 4500, quantity = 2))
        val pedido = buildTableRoundRequests(items).single()
        assertEquals("""{"productId":"cafe","quantity":2,"displayedUnitPrice":4500}""", Json.encodeToString(AddOrderItemRequest.serializer(), pedido))
        // Como Retrofit: los nulos viajan explícitos, menos esta llave.
        val porRetrofit = Json { encodeDefaults = true }.encodeToJsonElement(AddOrderItemRequest.serializer(), pedido).jsonObject
        assertFalse(porRetrofit.containsKey("weightQuantity"))
    }

    // MARK: - Borrador

    @Test
    fun `P1 si la app muere, lo pesado sin enviar regresa con sus kilos`() = runTest {
        vm(borrador()).let { it.loadCheck(); advanceUntilIdle(); it.addProductByWeight(arrachera, 0.850) }

        val otra = vm(borrador())
        otra.loadCheck()
        advanceUntilIdle()

        assertEquals(listOf(Triple("Arrachera", 0.85, 35700)), otra.renglones())
    }

    @Test
    fun `P1 si la app muere con la ronda sin encolar, se vuelve a mandar con sus kilos`() = runTest {
        borrador().save("venue-1", "o1", emptyList(), mapOf("ronda" to listOf(PendingLine(pesada(0.850), null))))
        coEvery { syncOutbox.observarEstado("ronda") } returns flowOf(null)
        val vm = vm(borrador())

        vm.loadCheck()
        advanceUntilIdle()

        assertEquals(0.85, encoladas.single().renglonesDelIntent().single().getValue("weightQuantity").jsonPrimitive.double, 0.0)
    }

    @Test
    fun `P1 un borrador viejo sin kilos detiene toda la ronda y dice cual pesar`() = runTest {
        borrador().save("venue-1", "o1", listOf(PendingLine(pesada(null), null), PendingLine(CartItem(type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 4500), null)), emptyMap())
        val vm = vm(borrador())
        vm.loadCheck()
        advanceUntilIdle()

        vm.sendRound()
        advanceUntilIdle()

        assertTrue("nada salió, ni en línea ni a la cola", enviadas.isEmpty() && encoladas.isEmpty())
        assertEquals("Falta el peso de «Arrachera». Quita ese producto y agrégalo otra vez para pesarlo.", vm.actionMessage.value)
        assertTrue(vm.actionIsError.value)
        assertEquals("nada se pierde", 2, vm.pending.value.size)

        vm.removePending(vm.pending.value.first().item.id)
        vm.addProductByWeight(arrachera, 0.850)
        vm.sendRound()
        advanceUntilIdle()
        assertEquals(listOf(null, 0.85), enviadas.single().map { it.weightQuantity })
    }

    @Test
    fun `sin el producto en el catalogo la ronda no se detiene`() = runTest {
        borrador().save("venue-1", "o1", listOf(PendingLine(pesada(null), null)), emptyMap())
        catalogo.clear()
        val vm = vm(borrador())
        vm.loadCheck()
        advanceUntilIdle()
        vm.sendRound()
        advanceUntilIdle()
        assertEquals(1, enviadas.size)
    }

    // MARK: - Repetir

    private fun TestScope.conCuenta(vararg items: OrderDetailItem): TableOrderViewModel {
        val vm = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(OrderDetail(id = "o1", items = items.toList()))
        vm.loadCheck()
        advanceUntilIdle()
        return vm
    }

    private val enviada850 = OrderDetailItem(id = "i1", productId = "arrachera", productName = "Arrachera", unitPrice = 380.0, total = 323.0,
        weightQuantity = 0.85, course = "Fuertes", notes = "término medio")

    @Test
    fun `P1 Repetir copia lo normal y pide el peso de cada pieza, una tras otra, en su tiempo`() = runTest {
        val vm = conCuenta(enviada850, enviada850.copy(id = "i2", weightQuantity = 0.5, notes = null),
            OrderDetailItem(id = "i3", productId = "cafe", productName = "Café", unitPrice = 45.0, total = 90.0, quantity = 2, course = "Fuertes"))

        vm.repeatCourse("Fuertes")

        assertEquals("2 productos repetidos en Fuertes", vm.actionMessage.value)
        assertEquals(listOf("Café"), vm.pending.value.map { it.item.name })
        assertEquals(2, vm.porPesar.value.map { it.captura.apertura }.distinct().size)

        vm.pesar(0.720)                                                        // la primera se pesa
        assertEquals(1, vm.porPesar.value.size)
        vm.cerrarPesada(vm.porPesar.value.single().captura.apertura)           // la segunda se salta
        assertTrue(vm.porPesar.value.isEmpty())

        val nueva = vm.pending.value.last()
        assertEquals("al precio por kilo de HOY", listOf("Arrachera", 0.72, 30240, 1), listOf(nueva.item.name, nueva.item.weightKg, nueva.item.totalPrice, nueva.item.quantity))
        assertEquals(listOf("Fuertes", "término medio", "carnes", LAS_6), listOf(nueva.course, nueva.item.itemNote, nueva.item.categoryId, nueva.item.catalogAt))
        assertEquals(2, vm.pending.value.size)
    }

    @Test
    fun `Repetir algo que ya no esta en el catalogo se pesa al precio por kilo de la cuenta`() = runTest {
        catalogo.clear()
        val vm = conCuenta(enviada850)
        vm.repeatCourse("Fuertes")
        assertTrue(vm.pending.value.isEmpty())
        assertEquals(38000, vm.porPesar.value.single().captura.product.priceInCents)
        vm.pesar(1.0)
        assertEquals(38000 to null, vm.pending.value.single().item.let { it.totalPrice to it.catalogAt })
    }

    /** Se vendió por pieza y el dueño lo pasó a por kilo: dos piezas, dos pesadas, dos renglones distintos. */
    @Test
    fun `Repetir dos piezas de algo que ahora es por kilo pide dos pesos`() = runTest {
        val vm = conCuenta(enviada850.copy(quantity = 2, weightQuantity = null))
        vm.repeatCourse("Fuertes")
        assertEquals(listOf(Triple(1, 2, null), Triple(2, 2, null)), vm.porPesar.value.map { Triple(it.numero, it.de, it.kgYaAgregados) })
        vm.pesar(0.3)
        assertEquals("la que sigue sabe qué puede seguir en el plato", Triple(2, 2, 0.3), vm.porPesar.value.single().let { Triple(it.numero, it.de, it.kgYaAgregados) })
        vm.pesar(0.4)
        assertEquals(listOf(0.3, 0.4), vm.pending.value.map { it.item.weightKg })
        assertEquals("quitar uno no quita el otro", 2, vm.pending.value.map { it.item.id }.distinct().size)
    }

    @Test
    fun `Repetir lo que sigue por sincronizar tambien pide el peso`() = runTest {
        val vm = vm(sinRed = true)
        vm.addProductByWeight(arrachera, 0.850)
        vm.sendRound()
        advanceUntilIdle()
        assertEquals(1, vm.queued.value.size)

        vm.repeatCourse(null)

        assertTrue(vm.pending.value.isEmpty())
        vm.pesar(0.500)
        assertEquals(listOf(Triple("Arrachera", 0.5, 21000)), vm.renglones())
    }

    // MARK: - Sin internet

    @Test
    fun `P1 separar sin internet ensena los kilos y el importe del renglon, no el del kilo`() = runTest {
        val vm = vm(sinRed = true)
        vm.addProductByWeight(arrachera, 0.850)
        vm.addProduct(cafe); vm.addProduct(cafe)
        vm.sendRound()
        advanceUntilIdle()
        assertEquals(listOf(Triple(0.85, 420.0, 357.0), Triple(null, 45.0, 90.0)), vm.splittableItems.value.map { Triple(it.weightQuantity, it.unitPrice, it.total) })
    }

    /** hz:a9657299:D3: «Separar en otra cuenta» enseñaba el precio base de lo «Por sincronizar», sin extras ni cortesía. */
    @Test
    fun `separar sin internet ensena el mismo importe que la mesa, con extras y cortesia`() = runTest {
        val vm = vm(sinRed = true)
        vm.addProductWithModifiers(cafe, 2, listOf(com.avoqado.pos.pos.data.model.SelectedModifier("g", "Opciones", "m", "Extra", 1000)), null)
        vm.addProductWithModifiers(cafe, 1, emptyList(), null, isCortesia = true, cortesiaReason = "Cortesía autorizada")
        vm.sendRound()
        advanceUntilIdle()
        assertEquals(listOf(110.0, 0.0), vm.splittableItems.value.map { it.total })
    }

    @Test
    fun `P1 el saldo sin red cuenta kilos por precio`() {
        assertEquals(35700 + 9000, valorRondaSinRedComprobado(listOf(pesada(0.850), CartItem(type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 4500, quantity = 2))))
        assertEquals(SaldoSinRed.Conocido(35700, 5000, hayCobro = true), saldoDeMesaProvisional(mapOf("r1" to listOf(pesada(0.850))),
            listOf(FilaDeLaOrden("open", "OPEN_TABLE", "PENDING", null), FilaDeLaOrden("r1", "ADD_ITEMS", "PENDING", null), FilaDeLaOrden("c1", "PAY_CASH", "PENDING", 5000))))
    }

    @Test
    fun `P1 si el SERVIDOR cobro otro precio por kilo, el importe se recalcula con sus kilos`() = runTest {
        val vm = vm(borrador(), sinRed = true)
        vm.addProductByWeight(arrachera, 0.850)
        vm.sendRound()
        advanceUntilIdle()
        val llave = vm.queued.value.single().externalId!!
        val cambio = CambioDePrecio(externalId = llave, productId = "arrachera", productName = "Arrachera", displayedUnitPriceCents = 42000, unitPriceCents = 38000)
        acuses.emit(SyncAck(llave.split(":")[1], "ACKED", result = buildJsonObject {
            put("orderId", "o1")
            put("priceChanges", Json.encodeToJsonElement(listOf(cambio)))
        }))
        advanceUntilIdle()
        val guardado = borrador().load("venue-1", "o1").rounds.values.single().single().item
        assertEquals("0.850 × $380.00", listOf(32300, 32300), listOf(vm.queued.value.single().item.totalPrice, guardado.totalPrice))
        assertEquals(0.85, guardado.weightKg!!, 0.0)
    }

    /** [kg] null = como lo guardaba la app vieja: una pieza a precio de kilo. */
    private fun pesada(kg: Double?) = CartItem(type = CartItemType.ProductItem("arrachera"), name = "Arrachera", unitPrice = 42000, weightKg = kg, catalogAt = LAS_6)

    private companion object { const val LAS_6 = "2026-12-21T18:00:00.000Z" }
}
