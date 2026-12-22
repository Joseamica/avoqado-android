package com.avoqado.pos.customers

import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.ResultadoDeCanje
import com.avoqado.pos.articles.data.SaldoDelCliente
import com.avoqado.pos.articles.data.model.CreditBalanceItem
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.data.DesenlaceDeEntrega
import com.avoqado.pos.customers.data.PendingGrant
import com.avoqado.pos.customers.data.PendingGrantQueue
import com.avoqado.pos.customers.presentation.AvisoDeCanje
import com.avoqado.pos.customers.presentation.CANJE_SIN_RED
import com.avoqado.pos.customers.presentation.CustomerCreditsViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * La entrega de una membresía ocurre DESPUÉS de que el cliente ya pagó.
 * Si falla, tiene que pasar lo doble: quedarse en la cola (para no perder la entrega)
 * y avisarse (para que el mostrador se entere de que hay dinero cobrado sin
 * su contraparte). Silenciar el modal global no puede significar silenciar
 * también al cajero — ése fue el defecto que estas pruebas fijan.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CustomerCreditsGrantTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before fun setup() { Dispatchers.setMain(testDispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun buildViewModel(
        repo: ArticlesRepository,
        queue: PendingGrantQueue,
    ): CustomerCreditsViewModel {
        val roles: RoleManager = mockk()
        every { roles.canVenderPaquetes } returns true
        every { roles.canUsarPaquetes } returns true
        every { roles.canVerSaldoDePaquetes } returns true
        every { roles.canReadCreditPacks } returns true
        every { repo.creditPacks } returns MutableStateFlow(emptyList())
        // hz:5fad4f26:D4: la ficha tira los paquetes de quien salió antes de leer la lista; aquí la sesión no cambia.
        every { repo.vaciarSiCambioLaSesion() } returns false
        return CustomerCreditsViewModel(repo, queue, roles)
    }

    @Test
    fun `entrega rechazada tras el cobro se avisa como rechazo`() = runTest {
        val repo: ArticlesRepository = mockk()
        val queue: PendingGrantQueue = mockk(relaxed = true)
        coEvery { queue.entregarVenta("venta-1") } returns listOf(DesenlaceDeEntrega.RECHAZADA)

        val vm = buildViewModel(repo, queue)
        vm.entregarCobradas("venta-1")
        advanceUntilIdle()

        assertEquals(1, vm.undeliveredGrants.value)
        assertFalse(vm.entregaSoloEsperaRed.value)
    }

    @Test
    fun `sin red se dice sin alarma - espera sola`() = runTest {
        val repo: ArticlesRepository = mockk()
        val queue: PendingGrantQueue = mockk(relaxed = true)
        coEvery { queue.entregarVenta("venta-1") } returns listOf(DesenlaceDeEntrega.SIN_RED)

        val vm = buildViewModel(repo, queue)
        vm.entregarCobradas("venta-1")
        advanceUntilIdle()

        assertEquals(1, vm.undeliveredGrants.value)
        assertTrue(vm.entregaSoloEsperaRed.value)
    }

    @Test
    fun `entrega exitosa no avisa`() = runTest {
        val repo: ArticlesRepository = mockk()
        val queue: PendingGrantQueue = mockk(relaxed = true)
        coEvery { queue.entregarVenta("venta-1") } returns listOf(DesenlaceDeEntrega.ENTREGADA)

        val vm = buildViewModel(repo, queue)
        vm.entregarCobradas("venta-1")
        advanceUntilIdle()

        assertEquals(0, vm.undeliveredGrants.value)
    }

    @Test
    fun `avisa solo por las que fallaron cuando el carrito trae varias`() = runTest {
        val repo: ArticlesRepository = mockk()
        val queue: PendingGrantQueue = mockk(relaxed = true)
        coEvery { queue.entregarVenta("venta-1") } returns
            listOf(DesenlaceDeEntrega.ENTREGADA, DesenlaceDeEntrega.RECHAZADA, DesenlaceDeEntrega.SIN_RED)

        val vm = buildViewModel(repo, queue)
        vm.entregarCobradas("venta-1")
        advanceUntilIdle()

        assertEquals(2, vm.undeliveredGrants.value)
        assertFalse(vm.entregaSoloEsperaRed.value)
    }

    @Test
    fun `el aviso se limpia al acusarlo de recibo`() = runTest {
        val repo: ArticlesRepository = mockk()
        val queue: PendingGrantQueue = mockk(relaxed = true)
        coEvery { queue.entregarVenta("venta-1") } returns listOf(DesenlaceDeEntrega.SIN_RED)

        val vm = buildViewModel(repo, queue)
        vm.entregarCobradas("venta-1")
        advanceUntilIdle()
        assertEquals(1, vm.undeliveredGrants.value)

        vm.clearUndeliveredGrants()

        // Se limpia el AVISO, no la cola: descartar el modal nunca puede borrar el dinero.
        assertEquals(0, vm.undeliveredGrants.value)
        verify(exactly = 0) { queue.descartar(any()) }
    }

    // MARK: - La ficha del cliente

    private val pack = CreditPack(id = "pack-1", name = "10 clases", price = 500.0)
    private val fila = PendingGrant(id = "llave-1", venueId = "v", packId = "pack-1", customerId = "cli-1", createdAt = 1)

    @Test
    fun `la ficha guarda antes de mandar y al entregar cierra`() = runTest {
        val repo: ArticlesRepository = mockk(relaxed = true)
        val queue: PendingGrantQueue = mockk(relaxed = true)
        every { queue.guardarVentaDeFicha(pack, "cli-1", "Ana") } returns fila
        coEvery { queue.entregarDeFicha("llave-1") } returns DesenlaceDeEntrega.ENTREGADA
        var cerrada = false

        val vm = buildViewModel(repo, queue)
        vm.sell(pack, "cli-1", "Ana") { cerrada = true }
        advanceUntilIdle()

        coVerifyOrder {
            queue.guardarVentaDeFicha(pack, "cli-1", "Ana")
            queue.entregarDeFicha("llave-1")
        }
        assertTrue(cerrada)
        assertNull(vm.avisoDeVenta.value)
    }

    @Test
    fun `la ficha sin red no cierra ni pierde la venta - y lo dice`() = runTest {
        val repo: ArticlesRepository = mockk(relaxed = true)
        val queue: PendingGrantQueue = mockk(relaxed = true)
        every { queue.guardarVentaDeFicha(pack, "cli-1", "Ana") } returns fila
        coEvery { queue.entregarDeFicha("llave-1") } returns DesenlaceDeEntrega.SIN_RED
        var cerrada = false

        val vm = buildViewModel(repo, queue)
        vm.sell(pack, "cli-1", "Ana") { cerrada = true }
        advanceUntilIdle()

        assertFalse(cerrada)
        assertTrue(vm.avisoDeVenta.value!!.contains("guardada"))
        verify(exactly = 0) { queue.descartar(any()) }
    }

    @Test
    fun `la ficha rechazada ensena el motivo a quien lo toco`() = runTest {
        val repo: ArticlesRepository = mockk(relaxed = true)
        val queue: PendingGrantQueue = mockk(relaxed = true)
        every { queue.guardarVentaDeFicha(pack, "cli-1", "Ana") } returns fila
        coEvery { queue.entregarDeFicha("llave-1") } returns DesenlaceDeEntrega.RECHAZADA
        every { queue.motivoDe("llave-1") } returns "El paquete no está activo"

        val vm = buildViewModel(repo, queue)
        vm.sell(pack, "cli-1", "Ana") { }
        advanceUntilIdle()

        // La cajera ya cobró: lo ve aquí y se queda en la cuarentena aunque cierre la ventana.
        assertTrue(vm.avisoDeVenta.value!!.startsWith("El paquete no está activo"))
        verify(exactly = 0) { queue.descartar(any()) }
    }

    @Test
    fun `doble toque en vender no vende dos veces`() = runTest {
        val repo: ArticlesRepository = mockk(relaxed = true)
        val queue: PendingGrantQueue = mockk(relaxed = true)
        every { queue.guardarVentaDeFicha(pack, "cli-1", "Ana") } returns fila
        coEvery { queue.entregarDeFicha("llave-1") } returns DesenlaceDeEntrega.SIN_RED

        val vm = buildViewModel(repo, queue)
        vm.sell(pack, "cli-1", "Ana") { }
        vm.sell(pack, "cli-1", "Ana") { }
        advanceUntilIdle()

        verify(exactly = 1) { queue.guardarVentaDeFicha(any(), any(), any()) }
    }

    @Test
    fun `doble toque en canjear no registra dos usos`() = runTest {
        // hz:73e6a32c:D687: con un Ilimitado la pantalla no cambia al canjear, así que el segundo toque no se nota y quedaban 2 usos.
        val repo: ArticlesRepository = mockk(relaxed = true)
        val queue: PendingGrantQueue = mockk(relaxed = true)
        val enVuelo = CompletableDeferred<ResultadoDeCanje>()
        coEvery { repo.redeemCredit("saldo-1", any()) } coAnswers { enVuelo.await() }

        val vm = buildViewModel(repo, queue)
        vm.redeem("saldo-1", "cli-1") {}
        vm.redeem("saldo-1", "cli-1") {}   // mismo cuadro: el botón todavía no se apagó
        advanceUntilIdle()
        vm.redeem("saldo-1", "cli-1") {}   // con el primero esperando al servidor
        assertEquals("saldo-1", vm.busyBalanceId.value)
        enVuelo.complete(ResultadoDeCanje.Hecho)
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.redeemCredit(any(), any()) }
        assertNull(vm.busyBalanceId.value)

        // Terminado el primero, otro canje sí sale.
        vm.redeem("saldo-1", "cli-1") {}
        advanceUntilIdle()
        coVerify(exactly = 2) { repo.redeemCredit(any(), any()) }
    }

    // hz:16b4e757:D3: la ventana «Canjear crédito» dice cómo terminó. Antes se cerraba al tocar y una respuesta perdida no se veía.

    private fun saldo(id: String, quedan: Int) = CreditBalanceItem(id, "p1", 10, quedan)

    /** La ventana se abrió enseñando 5. */
    private suspend fun kotlinx.coroutines.test.TestScope.alCanjear(
        r: ResultadoDeCanje, sigueEnDuda: Boolean = r == ResultadoDeCanje.SinConfirmar,
    ): Triple<CustomerCreditsViewModel, ArticlesRepository, Int> {
        val repo: ArticlesRepository = mockk(relaxed = true)
        coEvery { repo.redeemCredit("saldo-1", 5) } returns r
        every { repo.canjeEnDuda("saldo-1") } returns sigueEnDuda
        var cerradas = 0
        val vm = buildViewModel(repo, mockk(relaxed = true))
        vm.load("cli-1")
        advanceUntilIdle()
        vm.abrirCanje(saldo("saldo-1", 5))
        vm.redeem("saldo-1", "cli-1") { cerradas++ }
        advanceUntilIdle()
        assertNull("el botón vuelve a servir", vm.busyBalanceId.value)
        return Triple(vm, repo, cerradas)
    }

    @Test
    fun `P1 canje hecho cierra la ventana y relee el saldo`() = runTest {
        val (vm, repo, cerradas) = alCanjear(ResultadoDeCanje.Hecho)
        assertEquals(1, cerradas)
        assertEquals(AvisoDeCanje(quedan = 5), vm.avisoDeCanje.value)
        coVerify(exactly = 2) { repo.fetchCustomerCredits("cli-1", any()) }
    }

    @Test
    fun `P1 canje en duda no cierra la ventana, lo dice en gris y relee el saldo`() = runTest {
        val (vm, repo, cerradas) = alCanjear(ResultadoDeCanje.SinConfirmar)
        assertEquals(0, cerradas)
        assertEquals(AvisoDeCanje(quedan = 5, enDuda = true), vm.avisoDeCanje.value)
        coVerify(exactly = 2) { repo.fetchCustomerCredits("cli-1", any()) }
    }

    @Test
    fun `P1 sin red lo dice en gris, y un no del SERVIDOR en rojo - ninguno cierra la ventana`() = runTest {
        val (sinRed, repo, cerradas) = alCanjear(ResultadoDeCanje.SinRed)
        assertEquals(0, cerradas)
        assertEquals(AvisoDeCanje(quedan = 5, texto = CANJE_SIN_RED), sinRed.avisoDeCanje.value)
        coVerify(exactly = 1) { repo.fetchCustomerCredits("cli-1", any()) }

        val (rechazado, _, cerradasPorError) = alCanjear(ResultadoDeCanje.Error("Los créditos han expirado"))
        assertEquals(0, cerradasPorError)
        assertEquals(AvisoDeCanje(quedan = 5, texto = "Los créditos han expirado", esError = true), rechazado.avisoDeCanje.value)
    }

    @Test
    fun `P1 el saldo ya era otro - la ventana sigue abierta con los que quedan, el siguiente toque manda ese numero y la lista se relee`() = runTest {
        val (vm, repo, cerradas) = alCanjear(ResultadoDeCanje.Error("ahora quedan 4", quedan = 4))
        assertEquals(0, cerradas)
        assertEquals(AvisoDeCanje(quedan = 4, texto = "ahora quedan 4", esError = true), vm.avisoDeCanje.value)
        coVerify(exactly = 2) { repo.fetchCustomerCredits("cli-1", any()) }

        coEvery { repo.redeemCredit("saldo-1", 4) } returns ResultadoDeCanje.Hecho
        var cerrada = false
        vm.redeem("saldo-1", "cli-1") { cerrada = true }
        advanceUntilIdle()
        assertTrue(cerrada)
    }

    @Test
    fun `P1 hecho - el siguiente espera a que el saldo se relea (en el carrito el renglon sigue a la vista), y a los 10 s ya no`() = runTest {
        val repo: ArticlesRepository = mockk(relaxed = true)
        coEvery { repo.redeemCredit("saldo-1", 5) } returns ResultadoDeCanje.Hecho
        val relectura = CompletableDeferred<SaldoDelCliente?>()
        val vm = buildViewModel(repo, mockk(relaxed = true))
        vm.load("cli-1")
        advanceUntilIdle()
        coEvery { repo.fetchCustomerCredits("cli-1", any()) } coAnswers { relectura.await() }

        fun canjear(): Boolean {
            var cerrada = false
            vm.abrirCanje(saldo("saldo-1", 5))
            vm.redeem("saldo-1", "cli-1") { cerrada = true }
            runCurrent()
            return cerrada
        }
        // Si no, el segundo canje saldría con el 5 de antes, y el SERVIDOR lo rechazaría por el propio.
        assertTrue("la ventana se cierra al momento", canjear())
        assertEquals("saldo-1", vm.busyBalanceId.value)
        relectura.complete(null)
        runCurrent()
        assertNull(vm.busyBalanceId.value)

        coEvery { repo.fetchCustomerCredits("cli-1", any()) } coAnswers { awaitCancellation() }
        assertTrue(canjear())
        advanceTimeBy(9_999)
        assertEquals("saldo-1", vm.busyBalanceId.value)
        advanceTimeBy(2)
        assertNull("con la red mala nadie se queda sin poder canjear", vm.busyBalanceId.value)
    }

    @Test
    fun `P1 cancelar el PIN al terminar un canje en duda dice las dos cosas`() = runTest {
        val (vm, _, cerradas) = alCanjear(ResultadoDeCanje.Error("No tienes permiso"), sigueEnDuda = true)
        assertEquals(0, cerradas)
        assertEquals(AvisoDeCanje(quedan = 5, enDuda = true, texto = "No tienes permiso", esError = true), vm.avisoDeCanje.value)
    }

    @Test
    fun `P1 al reabrir con un canje sin confirmar lo dice antes de tocar, y con otro saldo no`() = runTest {
        val repo: ArticlesRepository = mockk(relaxed = true)
        every { repo.canjeEnDuda("saldo-1") } returns true
        every { repo.canjeEnDuda("saldo-2") } returns false
        val vm = buildViewModel(repo, mockk(relaxed = true))
        vm.abrirCanje(saldo("saldo-1", 5))
        assertTrue(vm.avisoDeCanje.value.enDuda)
        vm.abrirCanje(saldo("saldo-2", 3))
        assertEquals(AvisoDeCanje(quedan = 3), vm.avisoDeCanje.value)
    }

    @Test
    fun `la ficha sin disco no manda nada`() = runTest {
        val repo: ArticlesRepository = mockk(relaxed = true)
        val queue: PendingGrantQueue = mockk(relaxed = true)
        every { queue.guardarVentaDeFicha(any(), any(), any()) } returns null

        val vm = buildViewModel(repo, queue)
        vm.sell(pack, "cli-1", "Ana") { }
        advanceUntilIdle()

        coVerify(exactly = 0) { queue.entregarDeFicha(any()) }
        assertTrue(vm.avisoDeVenta.value!!.contains("No se pudo guardar"))
    }
}
