package com.avoqado.pos.orders.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderDetailItem
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.routing.RoutableItem
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * Fake sobre un mock de [ComandaDispatcher]: captura lo último que se mandó a rutear (las
 * líneas y el `orderType`) y deja fijar qué contesta `dispatch`, sin repartir la configuración
 * de mockk por cada test. `resultado` es un `var` leído en cada llamada (vía `coAnswers`), así
 * que fijarlo ANTES de invocar `reimprimirComanda` cambia lo que el despachador "responde".
 */
private class DispatcherFalso {
    var resultado: EstadoDeComanda? = EstadoDeComanda.Salio
    /** Si no es nulo, `dispatch` LANZA esto en vez de contestar (disco, bind de la impresora). */
    var lanza: Exception? = null
    /** Lo que tarda en contestar: con la impresora apagada insiste cerca de un minuto. */
    var tardaMs = 0L
    var termino = false

    private val lineasSlot = slot<List<RoutableItem>>()
    private val orderTypeSlot = slot<String>()
    private val omitirSlot = slot<Boolean>()
    /** hz:15ec4b14:D25: lo que va arriba de los platillos (la nota de la cuenta), una vez por reimpresión. */
    val encabezados = mutableListOf<List<String>?>()

    val mock: ComandaDispatcher = mockk {
        coEvery {
            dispatch(any(), capture(lineasSlot), any(), capture(orderTypeSlot), any(), any(), any(), any(), any(), omitirSinComanda = capture(omitirSlot), encabezado = captureNullable(encabezados))
        } coAnswers { kotlinx.coroutines.delay(tardaMs); lanza?.let { throw it }; termino = true; resultado }
    }

    /** «No lleva comanda»: si la reimpresión pidió el filtro de las ventas del POS. */
    val ultimoOmitir: Boolean? get() = if (omitirSlot.isCaptured) omitirSlot.captured else null

    val ultimoOrderType: String? get() = if (orderTypeSlot.isCaptured) orderTypeSlot.captured else null
    val ultimasLineas: List<RoutableItem> get() = if (lineasSlot.isCaptured) lineasSlot.captured else emptyList()
}

/**
 * Task 6: en mostrador (sin mesas) una comanda que no sale no tenía NINGÚN botón — el
 * equivalente de "Volver a imprimir" sólo vivía en `TableOrderViewModel.reprintComandas`. Este
 * archivo cubre `OrdersViewModel.reimprimirComanda`, su marca `REIMPRESIÓN` y que el resultado
 * se DIGA en vez de asumirse (el bug ya medido en este repo: T3 cantaba éxito sin haber
 * impreso nada).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OrdersReimprimirComandaTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val dispatcherFalso = DispatcherFalso()
    private val repository = mockk<OrdersRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)

    /**
     * El catálogo local — la MISMA fuente de la que el carrito saca `categoryId` al imprimir la
     * primera vez. Sin él, reimprimir mandaba todo a la estación por defecto (P1 #8 de Codex).
     */
    private val catalogo = MutableStateFlow(
        listOf(
            Product(id = "prod-1", name = "Café", categoryId = "cat-bebidas"),
            Product(id = "prod-2", name = "Muffin", categoryId = "cat-panaderia"),
            Product(id = "prod-3", name = "Té", categoryId = "cat-bebidas"),
        ),
    )
    private val productsRepository = mockk<ProductsRepository>(relaxed = true).also {
        every { it.products } returns catalogo
    }

    // 3 artículos, los tres con productId — ninguno se queda fuera del filtro que reusa
    // TableOrderViewModel.reprintComandas (sólo PRODUCTOS reales van a cocina).
    private val ordenDePrueba = OrderDetail(
        id = "orden-1",
        orderNumber = "ORD-0001",
        items = listOf(
            OrderDetailItem(id = "item-1", productId = "prod-1", productName = "Café", quantity = 1),
            OrderDetailItem(id = "item-2", productId = "prod-2", productName = "Muffin", quantity = 2),
            OrderDetailItem(id = "item-3", productId = "prod-3", productName = "Té", quantity = 1),
        ),
    )

    @Before
    fun setup() {
        every { secureStorage.venueId } returns "venue-1"
        every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba)
        coEvery { repository.loadOrderDetail(any(), any(), any()) } returns null
        every { repository.orders } returns MutableStateFlow(emptyList())
        every { repository.avisoDeLaLista } returns kotlinx.coroutines.flow.MutableStateFlow<String?>(null) // D6: la lista que se pinta los combina
        every { repository.copiaVistaA } returns kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
        every { repository.lecturaDelServidorEn } returns kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
        every { repository.listaSinRed } returns kotlinx.coroutines.flow.MutableStateFlow(false)
    }

    private fun createViewModel(cuentas: com.avoqado.pos.tables.data.TableServiceRepository? = null): OrdersViewModel {
        val refreshGateFactory = mockk<RefreshGateFactory>()
        every { refreshGateFactory.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO })
        return OrdersViewModel(repository, refreshGateFactory, dispatcherFalso.mock, secureStorage, productsRepository, cuentas = cuentas)
    }

    @Test
    fun `reimprimir rearma la comanda desde la orden y la manda marcada como REIMPRESION`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectOrder("orden-1")
        viewModel.reimprimirComanda("orden-1")
        assertEquals("REIMPRESIÓN", dispatcherFalso.ultimoOrderType)
        assertEquals(3, dispatcherFalso.ultimasLineas.size)
    }

    /** La nota que manda es la que resuelve la mesa con lo que se veía; «Cancelada: …» no es una nota. */
    @Test
    fun `hz15ec4b14 D25 la reimpresion lleva la nota de la cuenta`() = runTest {
        val cuentas = mockk<com.avoqado.pos.tables.data.TableServiceRepository>(relaxed = true) {
            coEvery { tipoElegidoAqui(any(), any(), any()) } returns null
        }
        fun reimprime(resuelta: String?, estado: String = "CONFIRMED", con: com.avoqado.pos.tables.data.TableServiceRepository? = cuentas): List<String>? {
            coEvery { cuentas.notaAhora("venue-1", "orden-1", "sin nuez", any()) } returns resuelta
            every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(specialRequests = "sin nuez", status = estado))
            createViewModel(con).apply { selectOrder("orden-1"); reimprimirComanda("orden-1") }
            return dispatcherFalso.encabezados.last()
        }
        val lineas = com.avoqado.pos.core.domain.printing.lineasDeNota("sin gluten")
        assertEquals(lineas, reimprime("sin gluten"))
        assertNull("la quitaron", reimprime(null))
        assertNull(reimprime("sin gluten", estado = "CANCELLED"))
        assertEquals(com.avoqado.pos.core.domain.printing.lineasDeNota("sin nuez"), reimprime(null, con = null))
        assertEquals(4, dispatcherFalso.encabezados.size)
    }

    /** hz:0dc01bdd:D1: el SERVIDOR abre las ventas con vales de área como TAKEOUT: tampoco lo eligió nadie. */
    @Test
    fun `D1 la reimpresion de una venta con vales no dice Para llevar`() = runTest {
        every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(type = "TAKEOUT", source = "AVOQADO_ANDROID"))
        every { repository.orders } returns MutableStateFlow(listOf(com.avoqado.pos.orders.data.model.OrderSummary(id = "orden-1", esDeVales = true)))
        createViewModel().apply { selectOrder("orden-1"); reimprimirComanda("orden-1") }
        assertEquals("REIMPRESIÓN", dispatcherFalso.ultimoOrderType)
    }

    /** hz:0dc01bdd:D1: la terminal guarda TAKEOUT en todas sus ventas sin que nadie lo elija (hz:0dc01bdd:D2): de ella no se dice. */
    @Test
    fun `D1 la reimpresion dice Para llevar si se eligio en el POS, y no lo inventa en una venta de la terminal`() = runTest {
        every { repository.orders } returns MutableStateFlow(listOf(com.avoqado.pos.orders.data.model.OrderSummary(id = "orden-1")))
        listOf("AVOQADO_ANDROID" to "Para llevar · REIMPRESIÓN", "TPV" to "REIMPRESIÓN", null to "REIMPRESIÓN").forEach { (fuente, esperado) ->
            every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(type = "TAKEOUT", source = fuente))
            createViewModel().apply { selectOrder("orden-1"); reimprimirComanda("orden-1") }
            assertEquals("$fuente", esperado, dispatcherFalso.ultimoOrderType)
        }
        every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(type = "DINE_IN", source = "AVOQADO_ANDROID"))
        createViewModel().apply { selectOrder("orden-1"); reimprimirComanda("orden-1") }
        assertEquals("REIMPRESIÓN", dispatcherFalso.ultimoOrderType)
    }

    /**
     * hz:0dc01bdd:D1 (Codex r1 #6): una mesa abierta en el POS también nace con `source` TPV. Ahí el tipo sí lo eligió alguien; y «Recoger» o
     * «Entrega» nadie los pone solo, tenga mesa o no (otra cuenta ya pudo ocupar la suya).
     */
    @Test
    fun `D1 la reimpresion de una mesa cobrada dice el tipo que eligio el mesero`() = runTest {
        listOf(
            Triple("TAKEOUT", true, "Para llevar · REIMPRESIÓN"), Triple("DELIVERY", true, "Entrega · REIMPRESIÓN"),
            Triple("PICKUP", false, "Recoger · REIMPRESIÓN"), Triple("TAKEOUT", false, "REIMPRESIÓN"), Triple("DINE_IN", true, "REIMPRESIÓN"),
        ).forEach { (tipo, mesa, esperado) ->
            every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(type = tipo, source = "TPV", esDeMesa = mesa))
            createViewModel().apply { selectOrder("orden-1"); reimprimirComanda("orden-1") }
            assertEquals("$tipo mesa=$mesa", esperado, dispatcherFalso.ultimoOrderType)
        }
    }

    /** hz:0dc01bdd:D1 (Codex r1 #7): la seña de vales viene en la lista, y al cambiar de filtro la lista se vacía con la venta aún abierta. */
    @Test
    fun `D1 cambiar el filtro con la venta abierta no inventa ni pierde el tipo`() = runTest {
        listOf(true to "REIMPRESIÓN", false to "Para llevar · REIMPRESIÓN", null to "Para llevar · REIMPRESIÓN").forEach { (vales, esperado) ->
            every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(type = "TAKEOUT", source = "AVOQADO_ANDROID"))
            val lista = MutableStateFlow(listOf(com.avoqado.pos.orders.data.model.OrderSummary(id = "orden-1", esDeVales = vales)))
            every { repository.orders } returns lista
            createViewModel().apply { selectOrder("orden-1"); lista.value = emptyList(); reimprimirComanda("orden-1") }
            assertEquals("vales=$vales", esperado, dispatcherFalso.ultimoOrderType)
        }
    }

    /** hz:0dc01bdd:D1 (Codex r3 #6): «Reintentar» vuelve a abrir la misma venta, ya con otro filtro: su fila no está en la lista. */
    @Test
    fun `D1 Reintentar con otro filtro no pierde el tipo ni se lo pasa a otra venta`() = runTest {
        every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(type = "TAKEOUT", source = "AVOQADO_ANDROID"))
        val lista = MutableStateFlow(listOf(com.avoqado.pos.orders.data.model.OrderSummary(id = "orden-1")))
        every { repository.orders } returns lista
        val cuentas = createViewModel()
        cuentas.selectOrder("orden-1"); lista.value = emptyList(); cuentas.selectOrder("orden-1"); cuentas.reimprimirComanda("orden-1")
        assertEquals("Para llevar · REIMPRESIÓN", dispatcherFalso.ultimoOrderType)

        every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(id = "orden-2", type = "TAKEOUT", source = "AVOQADO_ANDROID"))
        createViewModel().apply { lista.value = listOf(com.avoqado.pos.orders.data.model.OrderSummary(id = "orden-1")); selectOrder("orden-1")
            lista.value = emptyList(); selectOrder("orden-2"); reimprimirComanda("orden-2") }
        assertEquals("REIMPRESIÓN", dispatcherFalso.ultimoOrderType)
    }

    /** hz:0dc01bdd:D1 (Codex r4 #6): lo eligió el MESERO en este aparato y todavía no sube: la cuenta que ve Cuentas trae el de antes. */
    @Test
    fun `D1 la reimpresion dice el tipo que este aparato todavia no sube`() = runTest {
        every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(type = "DINE_IN", source = "TPV", esDeMesa = true))
        for ((porSubir, esperado) in listOf("PICKUP" to "Recoger · REIMPRESIÓN", "TAKEOUT" to "Para llevar · REIMPRESIÓN", null to "REIMPRESIÓN")) {
            val mesas = mockk<com.avoqado.pos.tables.data.TableServiceRepository>(relaxed = true) { coEvery { tipoElegidoAqui("venue-1", "orden-1", any()) } returns porSubir }
            createViewModel(mesas).apply { selectOrder("orden-1"); reimprimirComanda("orden-1") }
            assertEquals("$porSubir", esperado, dispatcherFalso.ultimoOrderType)
        }
        every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(type = "PICKUP", source = "TPV", esDeMesa = true))
        createViewModel(mockk(relaxed = true) { coEvery { tipoElegidoAqui(any(), any(), any()) } returns "DINE_IN" }).apply { selectOrder("orden-1"); reimprimirComanda("orden-1") }
        assertEquals("REIMPRESIÓN", dispatcherFalso.ultimoOrderType)
    }

    /** hz:0dc01bdd:D1 (Codex r5 #4): se confirma con la cuenta ya abierta. Vale la cola de cuando se pidió ESA cuenta, no la de un intento que falló. */
    @Test
    fun `D1 la reimpresion pregunta con la cola de cuando se leyo la cuenta a la vista`() = runTest {
        val leida = ordenDePrueba.copy(type = "DINE_IN", source = "TPV", esDeMesa = true)
        every { repository.selectedOrder } returns MutableStateFlow(leida)
        coEvery { repository.loadOrderDetail("orden-1", any(), any()) } returnsMany listOf(leida, null)
        val (alLeer, alFallar) = List(2) { com.avoqado.pos.core.data.sync.AlPedirLaCuenta(it.toLong(), emptySet()) }
        val mesas = mockk<com.avoqado.pos.tables.data.TableServiceRepository>(relaxed = true) {
            coEvery { alPedirLaCuenta("venue-1") } returnsMany listOf(alLeer, alFallar)
            coEvery { tipoElegidoAqui("venue-1", "orden-1", any()) } answers { "PICKUP".takeIf { thirdArg<Any?>() === alLeer } }
        }
        createViewModel(mesas).apply { selectOrder("orden-1"); selectOrder("orden-1"); reimprimirComanda("orden-1") }
        assertEquals("Recoger · REIMPRESIÓN", dispatcherFalso.ultimoOrderType)
    }

    /** hz:0dc01bdd:D1 (Codex r6 #6): tocó una cuenta y enseguida otra; la respuesta de la primera llega al final. */
    @Test
    fun `D1 la respuesta atrasada de otra cuenta no cambia lo que dice la reimpresion`() = runTest {
        val dos = ordenDePrueba.copy(id = "orden-2", type = "DELIVERY", source = "TPV", esDeMesa = true)
        every { repository.selectedOrder } returns MutableStateFlow(dos)
        val atrasada = kotlinx.coroutines.CompletableDeferred<OrderDetail?>()
        coEvery { repository.loadOrderDetail("orden-1", any(), any()) } coAnswers { atrasada.await() }
        coEvery { repository.loadOrderDetail("orden-2", any(), any()) } returns dos
        val mesas = mockk<com.avoqado.pos.tables.data.TableServiceRepository>(relaxed = true) {
            coEvery { alPedirLaCuenta("venue-1") } returns com.avoqado.pos.core.data.sync.AlPedirLaCuenta(9L, emptySet())
            coEvery { tipoElegidoAqui("venue-1", "orden-2", any()) } answers { "PICKUP".takeIf { thirdArg<Any?>() == null } }
        }
        createViewModel(mesas).apply { selectOrder("orden-1"); selectOrder("orden-2"); atrasada.complete(ordenDePrueba); reimprimirComanda("orden-2") }
        assertEquals("Entrega · REIMPRESIÓN", dispatcherFalso.ultimoOrderType)
    }

    /**
     * hz:0dc01bdd:D1 (Codex r2 #9): la cuenta que abre «Usar puntos» encima de Cobrar no sale de la lista de Cuentas. Ésa la acaba de armar la
     * cajera y nunca es de vales (no se pueden pagar después).
     */
    @Test
    fun `D1 la venta que abre Usar puntos conserva su Para llevar al reimprimir`() = runTest {
        val propia = mockk<OrdersRepository.LectorDeCuenta>(relaxed = true)
        every { propia.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(type = "TAKEOUT", source = "AVOQADO_ANDROID"))
        every { repository.lectorPropio() } returns propia
        createViewModel().apply { usarLibretaPropia(); selectOrder("orden-1"); reimprimirComanda("orden-1") }
        assertEquals("Para llevar · REIMPRESIÓN", dispatcherFalso.ultimoOrderType)
    }

    /** hz:4e5813dd:D2: la cocina no vuelve a preparar lo que Uber retiró del pedido. */
    @Test
    fun `lo que la app de reparto retiro no se vuelve a mandar a cocina`() = runTest {
        val (cafe, muffin, te) = ordenDePrueba.items!!
        every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(items = listOf(cafe, muffin.copy(retirado = true), te)))
        val viewModel = createViewModel()
        viewModel.selectOrder("orden-1")
        viewModel.reimprimirComanda("orden-1")
        assertEquals(listOf("item-1", "item-3"), dispatcherFalso.ultimasLineas.map { it.orderItemId })
    }

    /** Auditoría r1 #1 y r2 #1: Uber retiró el producto con el pedido ya abierto, y la cajera sale de él antes de que conteste el servidor. */
    @Test
    fun `un pedido de app se relee antes de reimprimir y una venta del POS no espera a la red`() = runTest {
        val (cafe, muffin, te) = ordenDePrueba.items!!
        for ((fuente, esperadas) in listOf("UBER_EATS" to listOf("item-1", "item-3"), "AVOQADO_ANDROID" to listOf("item-1", "item-2", "item-3"))) {
            val aLaVista = MutableStateFlow<OrderDetail?>(ordenDePrueba.copy(source = fuente))
            every { repository.selectedOrder } returns aLaVista
            val viewModel = createViewModel()
            viewModel.selectOrder("orden-1")
            advanceUntilIdle()
            coEvery { repository.loadOrderDetail("orden-1", silencioso = true, reintento = false) } coAnswers {
                kotlinx.coroutines.delay(1_000)
                ordenDePrueba.copy(source = fuente, items = listOf(cafe, muffin.copy(retirado = true), te))
            }
            viewModel.reimprimirComanda("orden-1")
            aLaVista.value = null
            advanceUntilIdle()
            assertEquals(fuente, esperadas, dispatcherFalso.ultimasLineas.map { it.orderItemId })
        }
    }

    /** Sin red (la lectura silenciosa no cambia nada) o si nunca contesta, la comanda sale con lo que se ve. */
    @Test
    fun `si la relectura no contesta la comanda sale con lo que se ve`() = runTest {
        every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(source = "UBER_EATS"))
        val viewModel = createViewModel()
        viewModel.selectOrder("orden-1")
        advanceUntilIdle()
        coEvery { repository.loadOrderDetail("orden-1", silencioso = true, reintento = false) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        viewModel.reimprimirComanda("orden-1")
        advanceUntilIdle()
        assertEquals(3, dispatcherFalso.ultimasLineas.size)
        assertEquals(false, viewModel.isReimprimiendoComanda.value)
        // La segunda vez, mientras relee, no se ve el resultado de la primera.
        assertEquals("Comanda reimpresa", viewModel.mensajeDeReimpresion.value)
        viewModel.reimprimirComanda("orden-1")
        runCurrent()
        assertEquals(true, viewModel.isReimprimiendoComanda.value)
        assertEquals(null, viewModel.mensajeDeReimpresion.value)
        advanceUntilIdle()
    }

    // MARK: - «No lleva comanda» (10-nov-2026): sólo una venta del POS se filtra, por su `source`

    @Test
    fun reimprimir_orden_pos_omite() = runTest {
        for (fuente in listOf("AVOQADO_ANDROID", "AVOQADO_IOS", "TPV")) {
            every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(source = fuente))
            dispatcherFalso.resultado = EstadoDeComanda.SinComanda
            val viewModel = createViewModel()
            viewModel.selectOrder("orden-1")
            viewModel.reimprimirComanda("orden-1")
            assertEquals(fuente, true, dispatcherFalso.ultimoOmitir)
            assertEquals(fuente, EstadoDeComanda.SinComanda.MENSAJE, viewModel.mensajeDeReimpresion.value)
        }
    }

    /** Review Focus 2: un pedido de Uber/Rappi, de la web o de origen desconocido se reimprime EXACTAMENTE como hoy. */
    @Test
    fun reimprimir_orden_uber_o_web_como_hoy() = runTest {
        for (fuente in listOf("UBER_EATS", "RAPPI", "WEB", "QR", "POS", "KIOSK", null)) {
            every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(source = fuente))
            val viewModel = createViewModel()
            viewModel.selectOrder("orden-1")
            viewModel.reimprimirComanda("orden-1")
            assertEquals("$fuente", false, dispatcherFalso.ultimoOmitir)
        }
    }

    @Test
    fun `si la reimpresion no sale, lo DICE (no canta exito como el bug de la T3)`() = runTest {
        dispatcherFalso.resultado = EstadoDeComanda.NoSalio(listOf("Cocina"), "sin conexion", "ORD-0001")
        val viewModel = createViewModel()
        viewModel.selectOrder("orden-1")
        viewModel.reimprimirComanda("orden-1")
        assertEquals("No salió la comanda de: Cocina · sin conexion", viewModel.mensajeDeReimpresion.value)
    }

    /**
     * P1: el despacho corre en un `viewModelScope.launch` con `try/finally` y SIN `catch`. Si `dispatch` lanzaba, la
     * excepción no tenía quién la atrapara y cerraba la app. `runTest` falla con cualquier excepción no atrapada de una
     * coroutine, así que sin el arreglo esta prueba truena con «disco lleno» en vez de llegar al assert.
     */
    @Test
    fun `P1 si el despacho lanza, la app no se cae y lo DICE con la causa`() = runTest {
        dispatcherFalso.lanza = IllegalStateException("disco lleno")
        val viewModel = createViewModel()
        viewModel.selectOrder("orden-1")
        viewModel.reimprimirComanda("orden-1")
        advanceUntilIdle()
        assertEquals("No salió la comanda de: Cocina · disco lleno", viewModel.mensajeDeReimpresion.value)
        assertEquals(false, viewModel.isReimprimiendoComanda.value)
    }

    @Test
    fun `un pedido sin artículos con productId lo DICE en vez de cantar exito`() = runTest {
        every { repository.selectedOrder } returns MutableStateFlow(
            ordenDePrueba.copy(items = listOf(OrderDetailItem(id = "cargo-1", productId = null, productName = "Cargo por servicio"))),
        )
        val viewModel = createViewModel()
        viewModel.selectOrder("orden-1")
        viewModel.reimprimirComanda("orden-1")
        assertEquals("No hay productos para reimprimir en esta cuenta", viewModel.mensajeDeReimpresion.value)
    }

    /**
     * P1 #8 de la auditoría de Codex (2026-09-07). `RoutableItem.categoryId` iba en `null`, y
     * la categoría es lo que decide a qué estación va cada producto: un café que se imprime en
     * Barra por una regla de categoría se iba a Cocina —la estación por defecto— en silencio.
     *
     * Se resuelve del catálogo local por `productId`, igual que hace el carrito.
     */
    @Test
    fun `P1 reimprimir resuelve la CATEGORIA de cada producto, no la manda en null`() = runTest {
        val viewModel = createViewModel()

        viewModel.selectOrder("orden-1")
        viewModel.reimprimirComanda("orden-1")
        advanceUntilIdle()

        val categorias = dispatcherFalso.ultimasLineas.associate { it.productId to it.categoryId }
        assertEquals("sin categoría, el ruteo por categoría no aplica y todo cae en la default", "cat-bebidas", categorias["prod-1"])
        assertEquals("cat-panaderia", categorias["prod-2"])
        assertEquals("cat-bebidas", categorias["prod-3"])
    }

    /**
     * P1 #9 de la auditoría de Codex (2026-09-07). En tablet, el cajero puede seleccionar OTRO
     * pedido mientras una reimpresión sigue en vuelo. El resultado se publicaba a secas, así que
     * el pedido B mostraba «Comanda reimpresa» — de una reimpresión que fue de A y que B nunca
     * pidió. Atarlo al id no lo PIERDE: reaparece al volver a A.
     */
    @Test
    fun `P1 el resultado de reimprimir A no aparece dentro de B`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectOrder("orden-1")
        viewModel.reimprimirComanda("orden-1")
        advanceUntilIdle()
        assertNotNull("la reimpresión de A no dijo nada", viewModel.mensajeDeReimpresion.value)

        // El cajero abre otro pedido.
        viewModel.selectOrder("orden-2")
        assertNull(
            "el pedido B enseñó el resultado de una reimpresión que fue de A",
            viewModel.mensajeDeReimpresion.value,
        )

        // Y al volver a A, su resultado sigue ahí — no se perdió, sólo estaba en su sitio.
        viewModel.selectOrder("orden-1")
        assertNotNull("el resultado de A se perdió al ir y volver", viewModel.mensajeDeReimpresion.value)
    }

    /** hz:7f6c365e:D4 (auditoría r1 #1): entre intento e intento no hay nada en camino, y el cambio de persona cierra esta pantalla. */
    @Test
    fun `P1 la reimpresion sigue insistiendo aunque entre otra persona`() = runTest {
        dispatcherFalso.tardaMs = 50_000
        val viewModel = createViewModel()
        val pantalla = androidx.lifecycle.ViewModelStore().apply { put("Más", viewModel) }
        viewModel.selectOrder("orden-1")
        viewModel.reimprimirComanda("orden-1")
        runCurrent()

        pantalla.clear()
        advanceUntilIdle()

        assertTrue("la comanda se quedó a medias y nadie se entera", dispatcherFalso.termino)
    }

    /** hz:a5bfc2b4:D1: ya se pagó y espera a que termine su clase; el papel de este aparato haría que la barra lo prepare antes de tiempo. */
    @Test
    fun `P1 la comanda de un pedido que sale solo a su hora no se imprime desde Cuentas`() = runTest {
        for ((retenida, renglones) in listOf(true to 0, false to 3, null to 3)) {
            every { repository.selectedOrder } returns MutableStateFlow(ordenDePrueba.copy(retenidaHastaLlegada = retenida))
            val viewModel = createViewModel()
            viewModel.selectOrder("orden-1")
            viewModel.reimprimirComanda("orden-1")
            advanceUntilIdle()
            assertEquals("retenida = $retenida", renglones, dispatcherFalso.ultimasLineas.size)
            assertEquals("retenida = $retenida", retenida != true, viewModel.mensajeDeReimpresion.value != null)
        }
    }
}
