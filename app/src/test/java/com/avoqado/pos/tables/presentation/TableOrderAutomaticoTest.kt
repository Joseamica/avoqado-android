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
import java.security.MessageDigest

/** hz:3d4be3d8:D3 · El descuento automático en una mesa: entra al agregar, viaja con la ronda y se quita con un toque. */
@OptIn(ExperimentalCoroutinesApi::class)
class TableOrderAutomaticoTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val carpeta = TemporaryFolder()

    private var hora = HoraFelizDePrueba()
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

    /** CA2-3: el botón de la hoja de tallas dijo «Agregar • $80.00»; si la hora termina antes de tocarlo, entra a $80. */
    @Test fun `la variante entra con lo que dijo su boton`() {
        val mesa = vm()
        val visto = mesa.automaticoDe(limonada)
        hora.termina()
        mesa.addProduct(limonada, visto)
        assertEquals(listOf(1 to 8000), mesa.cuantosYCuanto())
    }

    /** CA-1: la ficha y la ventana «Peso» enseñan el precio al abrirse; si la hora termina antes de «Agregar», entra lo que se leyó. */
    @Test fun `lo que ensenaron la ficha y la ventana de peso es lo que entra`() {
        val mesa = vm()
        val visto = mesa.automaticoDe(cafe)
        mesa.addProduct(jamon)
        val vistoPorKilo = mesa.automaticoDe(jamon)
        hora.termina()
        mesa.addProductWithModifiers(cafe, 3, listOf(avena), null, automatico = visto)
        mesa.agregarPesada(mesa.porPesar.value.first().captura.apertura, 0.537, vistoPorKilo)
        assertEquals(listOf(19605 - 3921, 22554 - 4511), mesa.renglones().map { it.totalPrice })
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

    // MARK: - Un renglón, una regla (sin enviar la cantidad sube tocando otra vez el producto)

    @Test fun `P1 a precio completo, si empieza la hora otro toque hace un renglon rebajado, y al terminar cada uno sigue con lo suyo`() {
        val mesa = vm()
        hora.termina()
        mesa.addProduct(limonada)
        hora.empieza()
        mesa.addProduct(limonada); mesa.addProduct(limonada)
        assertEquals(listOf(1 to 10000, 2 to 16000), mesa.cuantosYCuanto())
        hora.termina()
        mesa.addProduct(limonada)
        assertEquals(listOf(2 to 20000, 2 to 16000), mesa.cuantosYCuanto())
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

    /** hz:2eb4740a:D14 · «$10 menos» en 3 cafés de $50: lo que se vio es lo que se guarda y lo que se manda, aunque la regla ya no exista. */
    @Test fun `P1 un monto en 3 piezas son 120 en la mesa, al reabrir la app, en linea y en la cola`() = runTest {
        hora = HoraFelizDePrueba(reglas = listOf(HoraFelizDePrueba.DIEZ_MENOS))
        val mesa = vm()
        mesa.loadCheck(); advanceUntilIdle()
        repeat(3) { mesa.addProduct(cafe) }
        assertEquals(listOf(3 to 12000), mesa.cuantosYCuanto())
        val antes = mesa.pending.value

        hora = HoraFelizDePrueba(reglas = emptyList())
        val reabierta = vm()
        reabierta.loadCheck(); advanceUntilIdle()
        assertEquals(antes, reabierta.pending.value)
        assertEquals(12000, reabierta.pendingTotalCents)

        reabierta.sendRound(); advanceUntilIdle()
        assertEquals(listOf(3 to AutoDiscountRequest("firma-diez", HoraFelizDePrueba.AGREGADO)), enviadas.single().map { it.quantity to it.autoDiscount })
        assertEquals(listOf(json("""{"firma":"firma-diez","addedAt":"${HoraFelizDePrueba.AGREGADO}"}""")), automaticoEnlaCola())
    }

    /** Actualizar la app a media comida: el archivo de antes no trae `automatico`, `automaticoQuitado` ni, en los descuentos, `itemId`. */
    @Test fun `un borrador guardado por la version anterior conserva sus productos y sus precios`() = runTest {
        val viejo = """
            {"pending":[
              {"item":{"id":"r1","type":{"type":"com.avoqado.pos.pos.data.model.CartItemType.ProductItem","productId":"cafe"},"name":"Café",
                "subtitle":null,"unitPrice":5000,"quantity":3,"locked":false,"comboConExtras":false,"selectedModifiers":[{"groupId":"leches",
                "groupName":"Leches","modifierId":"avena","modifierName":"Leche de avena","priceInCents":1535,"note":null}],"itemNote":"tibio",
                "isCortesia":false,"itemDiscountPideAprobacion":false,"descuentoSugerido":false,"piezasEnCocina":0},
               "course":"Postres","seat":2,"externalId":null},
              {"item":{"id":"r2","type":{"type":"com.avoqado.pos.pos.data.model.CartItemType.ProductItem","productId":"limonada"},"name":"Limonada",
                "unitPrice":10000,"quantity":1,"itemDiscountId":"d1","itemDiscountType":"PERCENTAGE","itemDiscountValue":10.0,
                "itemDiscountName":"Empleados"},"course":null,"seat":null,"externalId":null},
              {"item":{"id":"r3","type":{"type":"com.avoqado.pos.pos.data.model.CartItemType.ProductItem","productId":"jamon"},"name":"Jamón",
                "unitPrice":42000,"quantity":1,"weightKg":0.537},"course":null,"seat":null,"externalId":null},
              {"item":{"id":"r4","type":{"type":"com.avoqado.pos.pos.data.model.CartItemType.CustomAmount"},"name":"Descorche",
                "unitPrice":15000,"quantity":1},"course":null,"seat":null,"externalId":null}],
             "rounds":{},"createdAtLocal":{},"redirectOrderId":null,"preparationRouting":{},"originalOrderIdsQ16":[],"tomadaAqui":false,
             "descartadas":[],"separadaDe":null,"separados":{},"tipoVisto":null,
             "cachedCheck":{"id":"o1","orderNumber":"ORD-1","total":80.0,"discountAmount":20.0,"version":3,
               "items":[{"id":"i1","productId":"limonada","productName":"Limonada","quantity":1,"unitPrice":100.0,"total":100.0}],
               "discounts":[{"id":"od1","name":"Cliente frecuente","amount":20.0,"ticketName":null,"congeladoPorVales":false,"discountId":"d2"}]}}
        """
        val archivo = MessageDigest.getInstance("SHA-256").digest("venue-1\u0000o1".toByteArray()).joinToString("") { "%02x".format(it) }
        carpeta.newFile("$archivo.json").writeText(viejo)

        val mesa = vm() // a media hora feliz: lo que ya se capturó no se rebaja solo
        mesa.loadCheck(); advanceUntilIdle()

        assertEquals(listOf("Café" to 3 * 6535, "Limonada" to 9000, "Jamón" to 22554, "Descorche" to 15000), mesa.renglones().map { it.name to it.totalPrice })
        assertEquals(listOf(null, "Empleados", null, null), mesa.renglones().map { it.nombreDelDescuento })
        assertEquals(Triple("tibio", "Postres", 2), mesa.pending.value.first().let { Triple(it.item.itemNote, it.course, it.seat) })
        assertEquals(20.0 to null, mesa.check.value?.discounts?.single()?.let { it.amount to it.itemId })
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
