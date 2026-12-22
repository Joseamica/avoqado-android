package com.avoqado.pos.tables.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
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
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.AddOrderItemRequest
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailModifier
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.UpdatedOrder
import com.avoqado.pos.tables.data.buildRepeatedTableLines
import com.avoqado.pos.tables.data.buildTableRoundRequests
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/**
 * 🔴 DINERO — «se cobra el precio que vio el cliente» en las rondas de MESAS (hz:nube0000:na04be1d; regla del founder, 17-oct, que
 * Cobrar ya cumple). El caso: la mesa se toma sin internet con un producto y un extra a $15; el dueño los sube a $20 en el panel; el
 * cliente paga los $30 que vio y la cuenta quedaba debiendo $10. El SERVIDOR sólo puede respetarlo si la tableta le dice qué mostró.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TableOrderPrecioQueVioElClienteTest {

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
    private val catalogo = mutableMapOf<String, Product>()

    /** Un café con su leche de avena, al mismo precio, como los trajo el catálogo de [hora]. */
    private fun cafe(pesos: Double, hora: String?) = Product(
        id = "cafe", name = "Café", priceValue = pesos, catalogAt = hora,
        modifierGroups = listOf(ProductModifierGroupEntry(group = ModifierGroupData("leches", "Leches", modifiers = listOf(Modifier("avena", "Leche de avena", pesos))))),
    )
    private fun avena(centavos: Int) = SelectedModifier("leches", "Leches", "avena", "Leche de avena", centavos)

    /** Lo que el SERVIDOR contesta a «Enviar»; sin cambios, todo quedó al precio mostrado. */
    private var cambios: (llave: String?) -> List<CambioDePrecio> = { emptyList() }
    private fun bajo(llave: String?, extra: String? = null) =
        CambioDePrecio(externalId = llave, productId = "cafe", productName = "Café", displayedUnitPriceCents = 2000, unitPriceCents = 1500, modifierId = extra)

    private fun vm(draftStore: TableRoundDraftStore? = null): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("se cayó justo después"))
        coEvery { repository.addRound(any(), any(), capture(enviadas), any()) } answers {
            Result.success(UpdatedOrder(id = "o1", version = 4, priceChanges = cambios(enviadas.last().first().externalId)))
        }
        every { syncOutbox.acks } returns acuses
        every { syncOutbox.pendingCount } returns MutableStateFlow(0)
        coEvery { syncOutbox.enqueue(any(), any(), capture(encoladas), any(), any(), any()) } answers { arg(3) } // el 6.º: la hora de lo recuperado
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

    private fun borrador() = TableRoundDraftStore(carpeta.root)

    /** Lo guardado en el aparato: de ahí sale el saldo con que se cobra la mesa sin internet. */
    private fun guardado(): CartItem = borrador().load("venue-1", "o1").rounds.values.single().single().item

    private fun preciosDe(renglon: JsonObject) = Triple(
        renglon["displayedUnitPrice"]?.jsonPrimitive?.int,
        renglon["displayedModifierPrices"]?.jsonObject?.mapValues { it.value.jsonPrimitive.int },
        renglon["catalogAt"]?.jsonPrimitive?.content,
    )

    @Test
    fun `la ronda lleva el precio que mostro la tableta, producto y extra, por la red y por la cola`() = runTest {
        val vm = vm()
        vm.addProductWithModifiers(cafe(15.0, LAS_6), 1, listOf(avena(1500)), null)

        vm.sendRound()
        advanceUntilIdle()

        val visto = Triple(1500, mapOf("avena" to 1500), LAS_6)
        assertEquals(visto, preciosDe(Json.encodeToJsonElement(enviadas.single().single()).jsonObject))
        // La red de seguridad lleva lo MISMO: si la respuesta se pierde, el reenvío cobra igual.
        assertEquals(visto, preciosDe(encoladas.single().getValue("items").jsonArray.single().jsonObject))
    }

    @Test
    fun `si la app muere, la ronda guardada se vuelve a mandar con el precio y la hora que se vieron`() = runTest {
        val renglon = CartItem(type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 1500, selectedModifiers = listOf(avena(1500)), catalogAt = LAS_6)
        borrador().save("venue-1", "o1", emptyList(), mapOf("ronda" to listOf(TableOrderViewModel.PendingLine(renglon, null))))
        coEvery { syncOutbox.observarEstado("ronda") } returns flowOf(null)
        val vm = vm(borrador())

        vm.loadCheck()
        advanceUntilIdle()

        assertEquals(Triple(1500, mapOf("avena" to 1500), LAS_6), preciosDe(encoladas.single().getValue("items").jsonArray.single().jsonObject))
    }

    @Test
    fun `lo que no es del catalogo viaja como siempre, y un extra con dos precios en el renglon no se manda`() {
        val libre = CartItem(type = CartItemType.CustomAmount, name = "Pan", unitPrice = 3000, catalogAt = LAS_6)
        val sinHora = CartItem(type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 1500, selectedModifiers = listOf(avena(1500)))
        val combo = CartItem(type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 4950, catalogAt = LAS_6,
            promotionInstanceId = "i", promotionId = "p", promotionGroupId = "g", promotionOptionId = "o")
        // Como Retrofit: los nulos viajan explícitos, menos estas llaves.
        val comoRetrofit = Json { encodeDefaults = true }
        buildTableRoundRequests(listOf(libre, sinHora, combo)).forEach { r ->
            assertTrue(comoRetrofit.encodeToJsonElement(r).jsonObject.keys.none { it in setOf("displayedUnitPrice", "displayedModifierPrices", "catalogAt") })
        }

        val cafe = CartItem(type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 1500, catalogAt = LAS_6)
        fun extras(vararg veces: Int) = buildTableRoundRequests(listOf(cafe.copy(selectedModifiers = veces.map(::avena)))).single()
        assertEquals("dos veces el mismo extra, un solo precio", mapOf("avena" to 1500), extras(1500, 1500).displayedModifierPrices)
        // El SERVIDOR sólo sabe un precio por extra: con dos distintos cobraría uno en las dos veces.
        assertNull(extras(1500, 2000).displayedModifierPrices)
        assertEquals("el producto sí va", 1500, extras(1500, 2000).displayedUnitPrice)
    }

    @Test
    fun `otro toque del mismo producto se junta solo si su precio no cambio`() = runTest {
        val vm = vm()
        fun toque(pesos: Double, hora: String) = vm.addProduct(Product(id = "cafe", name = "Café", priceValue = pesos, catalogAt = hora))
        toque(15.0, LAS_6)
        toque(15.0, LAS_7) // el catálogo se refrescó sin cambios: el mismo renglón, con la hora más nueva
        toque(20.0, LAS_8) // el dueño lo subió: otro renglón, para que cada taza se cobre a lo que se vio

        assertEquals(
            listOf(Triple(2, 1500, LAS_7), Triple(1, 2000, LAS_8)),
            vm.pending.value.map { Triple(it.item.quantity, it.item.unitPrice, it.item.catalogAt) },
        )
    }

    @Test
    fun `si el SERVIDOR cobro otro precio, Enviar lo dice y la cuenta lo pinta sin esperar la relectura`() = runTest {
        cambios = { llave -> listOf(bajo(llave), bajo(llave, extra = "avena")) }
        val vm = vm(borrador())
        vm.addProductWithModifiers(cafe(20.0, LAS_6), 2, listOf(avena(2000)), null)

        var aviso = ""
        vm.sendRound { _, texto -> aviso = texto }
        advanceUntilIdle()

        assertEquals(
            "Ronda enviada a cocina — Mesa 5\nCafé bajó de precio: ahora cuesta $15.00.\nUn extra de Café bajó de precio: ahora cuesta $15.00.",
            aviso,
        )
        assertEquals(6000, vm.queued.value.sumOf { it.item.totalPrice })
        assertEquals("y sin internet se cobra lo mismo que se ve", 6000, guardado().totalPrice)
        assertEquals("se alcanza a leer", 5_000L, TableOrderViewModel.duracionDelAvisoDeExito(aviso))
        assertEquals("y no le quita la pistola a la cuenta", true, TableOrderViewModel.dejaSeguirLaPistola(aviso))
        assertEquals("sin cambios, lo de siempre", 1_600L, TableOrderViewModel.duracionDelAvisoDeExito("Ronda enviada a cocina — Mesa 5"))
    }

    @Test
    fun `de una cortesia no se anuncia precio, de lo demas si`() = runTest {
        cambios = { llave -> listOf(bajo(llave), bajo(llave!!.removeSuffix("0") + "1").copy(productId = "te", productName = "Té")) }
        val vm = vm()
        vm.addProductWithModifiers(cafe(20.0, LAS_6), 1, emptyList(), null, isCortesia = true, cortesiaReason = "Cumpleaños")
        vm.addProductWithModifiers(cafe(20.0, LAS_6), 1, emptyList(), null)

        var aviso = ""
        vm.sendRound { _, texto -> aviso = texto }
        advanceUntilIdle()

        assertEquals("Ronda enviada a cocina — Mesa 5\nTé bajó de precio: ahora cuesta $15.00.", aviso)
    }

    @Test
    fun `la ronda que subio por la cola dice al confirmarse lo que se cobro distinto`() = runTest {
        val vm = vm(borrador())
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))
        vm.addProductWithModifiers(cafe(20.0, LAS_6), 1, emptyList(), null)
        vm.sendRound()
        advanceUntilIdle()
        val llave = vm.queued.value.single().externalId!!

        acuses.emit(SyncAck(llave.split(":")[1], "ACKED", result = buildJsonObject {
            put("orderId", "o1")
            putJsonArray("priceChanges") {
                addJsonObject {
                    put("externalId", llave); put("productId", "cafe"); put("productName", "Café")
                    put("displayedUnitPriceCents", 2000); put("unitPriceCents", 1500)
                }
            }
        }))
        advanceUntilIdle()

        val aviso = vm.actionMessage.value.orEmpty()
        assertEquals("Café bajó de precio: ahora cuesta $15.00.", aviso)
        assertEquals(5_000L, TableOrderViewModel.duracionDelAvisoDeExito(aviso))
        assertEquals("llega solo: no le quita la pistola a la cuenta", true, TableOrderViewModel.dejaSeguirLaPistola(aviso))
        // La red se volvió a caer antes de releer la cuenta: lo que se ve y lo que se cobra sin internet ya es lo cobrado.
        assertEquals(listOf(1500, 1500), listOf(vm.queued.value.single().item.totalPrice, guardado().totalPrice))
    }

    @Test
    fun `Repetir va al precio de hoy, producto y extra, y es el que se manda`() = runTest {
        catalogo["cafe"] = cafe(20.0, LAS_7)
        val vm = vm()
        val anterior = OrderDetailItem(id = "oi", productId = "cafe", productName = "Café", unitPrice = 15.0,
            modifiers = listOf(OrderDetailModifier("avena", "Leche de avena", 15.0, notes = "tibia")))
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(OrderDetail(id = "o1", total = 30.0, items = listOf(anterior)))
        vm.loadCheck()
        advanceUntilIdle()

        vm.repeatCourse(null)

        val copia = vm.pending.value.single().item
        assertEquals(4000, copia.totalPrice)
        assertEquals(LAS_7, copia.catalogAt)
        assertEquals("la nota de la parte se conserva", "tibia", copia.selectedModifiers.single().note)
        // Ya no está en el catálogo de la tableta: se queda con lo que decía la cuenta y sin hora no viaja (el SERVIDOR cobra lo de hoy).
        val sinCatalogo = buildRepeatedTableLines(listOf(anterior)).single()
        assertEquals(3000, sinCatalogo.totalPrice)
        assertNull(buildTableRoundRequests(listOf(sinCatalogo)).single().displayedUnitPrice)
    }

    private companion object {
        const val LAS_6 = "2026-12-21T18:00:00.000Z"
        const val LAS_7 = "2026-12-21T19:00:00.000Z"
        const val LAS_8 = "2026-12-21T20:00:00.000Z"
    }
}
