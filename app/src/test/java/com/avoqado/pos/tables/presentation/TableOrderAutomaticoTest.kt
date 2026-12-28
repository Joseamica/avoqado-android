package com.avoqado.pos.tables.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.data.model.AutoDiscountRequest
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.AddOrderItemRequest
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.UpdatedOrder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/** hz:3d4be3d8:D3 · El descuento automático en una mesa: entra al agregar, viaja con la ronda y se quita con un toque. */
@OptIn(ExperimentalCoroutinesApi::class)
class TableOrderAutomaticoTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val carpeta = TemporaryFolder()

    private val hora = HoraFelizDePrueba()
    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val syncOutbox = mockk<SyncOutbox>(relaxed = true)
    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val encoladas = mutableListOf<JsonObject>()
    private val enviadas = mutableListOf<List<AddOrderItemRequest>>()
    private var contesta: suspend () -> Result<UpdatedOrder> = { Result.success(UpdatedOrder(id = "o1", version = 4)) }

    private val limonada = Product(id = "limonada", name = "Limonada", priceValue = 100.0)
    private val cafe = Product(id = "cafe", name = "Café", priceValue = 50.0)
    private val jamon = Product(id = "jamon", name = "Jamón", priceValue = 420.0, soldByWeight = true)
    private val avena = SelectedModifier("leches", "Leches", "avena", "Leche de avena", 1535)

    private fun vm(automaticos: Boolean = true): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        coEvery { repository.addRound(any(), any(), capture(enviadas), any()) } coAnswers { contesta() }
        every { syncOutbox.acks } returns MutableSharedFlow<SyncAck>()
        every { syncOutbox.pendingCount } returns MutableStateFlow(0)
        coEvery { syncOutbox.enqueue(any(), any(), capture(encoladas), any(), any(), any()) } answers { arg(3) }
        every { productsRepository.getProduct(any()) } answers { listOf(limonada, cafe, jamon).firstOrNull { it.id == firstArg<String>() } }
        val red = mockk<ConnectivityMonitor>(relaxed = true) {
            every { isConnected } returns MutableStateFlow(true)
            every { sinRespuesta } returns MutableStateFlow(false)
        }
        val sesion = TableSession().apply {
            start(TableSession.Active("t1", "5", null, "o1", "ORD-1", 3, 0, TableSession.Mode.ORDERING))
        }
        return TableOrderViewModel(
            repository = repository, tableSession = sesion,
            printConfigRepository = mockk<PrintConfigRepository>(relaxed = true) { every { getCurrentConfig() } returns PrintConfig() },
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true),
            secureStorage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" },
            syncOutbox = syncOutbox, productsRepository = productsRepository, connectivityMonitor = red,
            timeEntryRepository = mockk(relaxed = true), comandaDispatcher = mockk(relaxed = true),
            comandasPendientesStore = mockk(relaxed = true), draftStore = TableRoundDraftStore(carpeta.root),
            ponAutomaticos = hora.pon.takeIf { automaticos },
        )
    }

    private fun TableOrderViewModel.renglones(): List<CartItem> = pending.value.map { it.item }
    private fun TableOrderViewModel.cuantosYCuanto() = renglones().map { it.quantity to it.totalPrice }
    private fun automaticoEnlaCola() = encoladas.last().getValue("items").jsonArray.map { it.jsonObject["autoDiscount"] }

    // MARK: - Al agregar

    @Test fun `en la hora el producto entra rebajado con su nombre y el total baja, y despues de la hora no`() {
        val mesa = vm()
        mesa.addProduct(limonada)
        assertEquals("Hora feliz" to 20.0, mesa.renglones().single().automaticoVigente?.let { it.nombre to it.porcentaje })
        assertEquals(8000, mesa.pendingTotalCents)

        hora.termina()
        mesa.addProduct(cafe)
        assertNull(mesa.renglones().last().automatico)
        assertEquals("lo que ya se vio no cambia", 8000 + 5000, mesa.pendingTotalCents)
    }

    @Test fun `el segundo toque se suma en la hora y despues va en su renglon`() {
        val mesa = vm()
        mesa.addProduct(limonada); mesa.addProduct(limonada)
        assertEquals(listOf(2 to 16000), mesa.cuantosYCuanto())
        hora.termina()
        mesa.addProduct(limonada); mesa.addProduct(limonada)
        assertEquals(listOf(2 to 16000, 2 to 20000), mesa.cuantosYCuanto())
    }

    @Test fun `en otro tiempo va en su renglon, tambien rebajado`() {
        val mesa = vm()
        mesa.addProduct(limonada)
        mesa.selectCourse("Postres")
        mesa.addProduct(limonada)
        assertEquals(listOf(null, "Postres"), mesa.pending.value.map { it.course })
        assertEquals(listOf(1 to 8000, 1 to 8000), mesa.cuantosYCuanto())
    }

    @Test fun `una cortesia no se rebaja ni recibe el siguiente toque`() {
        val mesa = vm()
        mesa.addProductWithModifiers(limonada, 1, emptyList(), null, isCortesia = true, cortesiaReason = "Cumpleaños")
        mesa.addProduct(limonada)
        assertEquals("el siguiente se cobra", listOf(1 to 0, 1 to 8000), mesa.cuantosYCuanto())
        assertNull(mesa.renglones().first().nombreDelDescuento)
    }

    /** Los centavos son los de Cobrar: 20 % de (50.00 + 15.35) × 3 = 39.21 y de 0.537 kg × $420 = 225.54 ⇒ 45.11. */
    @Test fun `con extras y por kilo, los mismos centavos que en Cobrar`() {
        val mesa = vm()
        mesa.addProductWithModifiers(cafe, 3, listOf(avena), "tibio")
        mesa.addProductByWeight(jamon, 0.537)
        assertEquals(listOf(3921, 4511), mesa.renglones().map { it.itemDiscountCents })
        assertEquals(listOf(19605 - 3921, 22554 - 4511), mesa.renglones().map { it.totalPrice })
    }

    @Test fun `un importe libre no se rebaja, y sin reglas todo sigue como hoy`() {
        val mesa = vm()
        mesa.addCustomAmount("Descorche", 15000)
        assertEquals(listOf(1 to 15000), mesa.cuantosYCuanto())
        val sinReglas = vm(automaticos = false)
        sinReglas.addProduct(limonada)
        assertEquals(10000, sinReglas.renglones().last().totalPrice)
    }

    // MARK: - Quitarlo

    @Test fun `Quitar lo deja a precio completo y no vuelve solo, y Volver a poner regresa el que ya tenia`() {
        val mesa = vm()
        mesa.addProduct(limonada)
        val renglon = mesa.renglones().single()
        mesa.quitarAutomatico(renglon.id)
        assertEquals(10000, mesa.pendingTotalCents)
        mesa.addProduct(limonada)
        assertEquals("otra pieza sigue sin él", listOf(2 to 20000), mesa.cuantosYCuanto())
        hora.termina()
        mesa.volverAPonerAutomatico(renglon.id)
        assertEquals("el que se vio, aunque la hora ya pasó", listOf(2 to 16000), mesa.cuantosYCuanto())
        assertEquals(renglon.automatico, mesa.renglones().single().automatico)
    }

    @Test fun `lo que ya se esta mandando no se cambia`() = runTest {
        val respuesta = CompletableDeferred<Result<UpdatedOrder>>()
        contesta = { respuesta.await() }
        val mesa = vm()
        mesa.addProduct(limonada)
        mesa.sendRound()
        testScheduler.runCurrent()
        assertTrue("montaje: en camino", mesa.isSending.value)
        mesa.quitarAutomatico(mesa.renglones().single().id)
        assertEquals("se vería sin él y viajaría con él", 8000, mesa.pendingTotalCents)
        respuesta.complete(Result.success(UpdatedOrder("o1", 4)))
        advanceUntilIdle()
    }

    // MARK: - La cantidad de un renglón sin enviar

    @Test fun `subir la cantidad despues de la hora separa las piezas de mas en el mismo tiempo y asiento`() {
        val mesa = vm()
        mesa.addProduct(limonada)
        val id = mesa.renglones().single().id
        mesa.cyclePendingSeat(id, 4)
        mesa.updatePendingQuantity(id, 2)
        assertEquals("en la hora, el mismo renglón", listOf(2 to 16000), mesa.cuantosYCuanto())
        hora.termina()
        mesa.updatePendingQuantity(id, 5)
        assertEquals(listOf(2 to 16000, 3 to 30000), mesa.cuantosYCuanto())
        assertEquals(listOf(1, 1), mesa.pending.value.map { it.seat })
        mesa.updatePendingQuantity(id, 3)
        assertEquals("la otra se junta con las de precio completo", listOf(2 to 16000, 4 to 40000), mesa.cuantosYCuanto())
        mesa.updatePendingQuantity(id, 1)
        assertEquals("bajar no separa nada", listOf(1 to 8000, 4 to 40000), mesa.cuantosYCuanto())
    }

    // MARK: - Lo que viaja y lo que se guarda

    @Test fun `la ronda lo manda igual en linea y en la cola, y el quitado no viaja`() = runTest {
        val mesa = vm()
        mesa.addProduct(limonada)
        mesa.addProduct(cafe)
        mesa.quitarAutomatico(mesa.renglones().last().id)
        hora.termina() // se manda después de la hora: va con la de cuando se agregó
        mesa.sendRound()
        advanceUntilIdle()
        assertEquals(listOf(AutoDiscountRequest("firma-hora", HoraFelizDePrueba.AGREGADO), null), enviadas.single().map { it.autoDiscount })
        assertEquals(listOf(json("""{"firma":"firma-hora","addedAt":"${HoraFelizDePrueba.AGREGADO}"}"""), null), automaticoEnlaCola())
    }

    @Test fun `al volver a abrir la app, lo que faltaba enviar esta identico`() = runTest {
        val mesa = vm()
        mesa.loadCheck(); advanceUntilIdle() // al abrir la mesa la pantalla carga la cuenta y su borrador
        mesa.addProduct(limonada)
        mesa.addProduct(cafe)
        mesa.quitarAutomatico(mesa.renglones().last().id)
        val antes = mesa.pending.value
        assertEquals("montaje", 8000 + 5000, mesa.pendingTotalCents)

        hora.termina()
        val reabierta = vm()
        reabierta.loadCheck()
        advanceUntilIdle()

        assertEquals(antes, reabierta.pending.value)
    }

    @Test fun `una ronda con una firma que el SERVIDOR no reconoce regresa a la mesa con su texto, y sin ella entra`() = runTest {
        val texto = "Un descuento de esta ronda no se pudo comprobar. Quítalo y vuelve a enviarla."
        contesta = { Result.failure(HttpException(Response.error<Any>(400, """{"message":"$texto","code":"AUTO_DISCOUNT_INVALIDO"}""".toResponseBody()))) }
        val mesa = vm()
        mesa.addProduct(limonada)
        val dichos = mutableListOf<Pair<Boolean, String>>()
        mesa.sendRound { ok, dicho -> dichos += ok to dicho }
        advanceUntilIdle()
        assertEquals(listOf(false to texto), dichos)
        assertEquals("sigue sin enviar", 8000, mesa.pendingTotalCents)

        contesta = { Result.success(UpdatedOrder("o1", 4)) }
        mesa.quitarAutomatico(mesa.renglones().single().id)
        mesa.sendRound()
        advanceUntilIdle()
        assertNull(enviadas.last().single().autoDiscount)
        assertTrue(mesa.pending.value.isEmpty())
    }

    // MARK: - Repetir

    private suspend fun kotlinx.coroutines.test.TestScope.conLimonadaEnviada(): TableOrderViewModel {
        val mesa = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(OrderDetail(id = "o1", total = 80.0, version = 4,
            items = listOf(OrderDetailItem(id = "i1", productId = "limonada", productName = "Limonada", unitPrice = 100.0, total = 100.0))))
        mesa.loadCheck()
        advanceUntilIdle()
        return mesa
    }

    @Test fun `Repetir lleva el de ahora, no el de la ronda vieja`() = runTest {
        val mesa = conLimonadaEnviada()
        mesa.repeatCourse(null)
        assertEquals("a las 18:30", listOf(1 to 8000), mesa.cuantosYCuanto())
        hora.termina()
        mesa.repeatCourse(null)
        assertEquals("a las 20:30", listOf(1 to 8000, 1 to 10000), mesa.cuantosYCuanto())
    }

    @Test fun `lo repetido por kilo se rebaja con la hora en que se peso`() = runTest {
        val mesa = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(OrderDetail(id = "o1", total = 420.0, version = 4,
            items = listOf(OrderDetailItem(id = "i1", productId = "jamon", productName = "Jamón", unitPrice = 420.0, total = 420.0, weightQuantity = 1.0))))
        mesa.loadCheck()
        advanceUntilIdle()
        mesa.repeatCourse(null)
        hora.termina()
        mesa.agregarPesada(mesa.porPesar.value.first().captura.apertura, 0.5)
        assertEquals(listOf(1 to 21000), mesa.cuantosYCuanto())
        assertEquals(CartItemType.ProductItem("jamon"), mesa.renglones().single().type)
    }
}
