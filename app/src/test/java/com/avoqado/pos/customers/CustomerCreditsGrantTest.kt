package com.avoqado.pos.customers

import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.ResultadoDeCanje
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.data.DesenlaceDeEntrega
import com.avoqado.pos.customers.data.PendingGrant
import com.avoqado.pos.customers.data.PendingGrantQueue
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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

    private class Ventana(val vm: CustomerCreditsViewModel, val repo: ArticlesRepository, var cerradas: Int = 0) {
        fun canjear() = vm.redeem("saldo-1", "cli-1") { cerradas++ }
        fun siEsOtro(ya: ResultadoDeCanje.Repetido) = vm.siEsOtro(ya, "saldo-1", "cli-1") { cerradas++ }
        fun lecturas(n: Int) = coVerify(exactly = n) { repo.fetchCustomerCredits("cli-1", any()) }
    }

    /** La clienta en pantalla y la ventana recién abierta. */
    private fun TestScope.ventana(vararg respuestas: ResultadoDeCanje): Ventana {
        val repo: ArticlesRepository = mockk(relaxed = true)
        coEvery { repo.redeemCredit("saldo-1", any()) } returnsMany respuestas.toList()
        val vm = buildViewModel(repo, mockk(relaxed = true))
        vm.load("cli-1")
        advanceUntilIdle()
        vm.abrirCanje()
        return Ventana(vm, repo)
    }

    private val pregunta = ResultadoDeCanje.Repetido("Lupita ya descontó 1 de Yoga a las 9:55 a.m. Quedan 4.", "mov-1")

    @Test
    fun `P1 canje hecho cierra la ventana y relee el saldo`() = runTest {
        val v = ventana(ResultadoDeCanje.Hecho)
        v.canjear()
        advanceUntilIdle()
        assertEquals(1, v.cerradas)
        assertNull("el botón vuelve a servir", v.vm.busyBalanceId.value)
        v.lecturas(2)
    }

    @Test
    fun `P1 lo que no quedo deja la ventana abierta y lo dice - el saldo se relee, salvo que no haya salido`() = runTest {
        val sinRed = ventana(ResultadoDeCanje.SinRed)
        sinRed.canjear()
        advanceUntilIdle()
        assertEquals(ResultadoDeCanje.SinRed, sinRed.vm.ultimoCanje.value)
        assertEquals(0, sinRed.cerradas)
        sinRed.lecturas(1)

        for (r in listOf(ResultadoDeCanje.SinConfirmar, ResultadoDeCanje.Error("Los créditos han expirado"), pregunta)) {
            val v = ventana(r)
            v.canjear()
            advanceUntilIdle()
            assertEquals(r, v.vm.ultimoCanje.value)
            assertEquals(0, v.cerradas)
            assertNull(v.vm.busyBalanceId.value)
            v.lecturas(2)
        }
    }

    @Test
    fun `P1 si es otro - va sobre el que se enseno, y asi sigue aunque se pierda la respuesta - otra ventana empieza de cero`() = runTest {
        val v = ventana(pregunta, ResultadoDeCanje.SinConfirmar, ResultadoDeCanje.Hecho, ResultadoDeCanje.Hecho)
        v.canjear()
        advanceUntilIdle()
        v.siEsOtro(pregunta)
        assertNull("mientras envía no enseña cómo terminó el toque anterior", v.vm.ultimoCanje.value)
        advanceUntilIdle()
        assertEquals(ResultadoDeCanje.SinConfirmar, v.vm.ultimoCanje.value)
        v.canjear()
        advanceUntilIdle()
        assertEquals(1, v.cerradas)

        v.vm.abrirCanje()
        assertNull(v.vm.ultimoCanje.value)
        v.canjear()
        advanceUntilIdle()
        coVerifyOrder {
            v.repo.abrirCanje()
            v.repo.redeemCredit("saldo-1", null)
            v.repo.redeemCredit("saldo-1", "mov-1")
            v.repo.redeemCredit("saldo-1", "mov-1")
            v.repo.abrirCanje()
            v.repo.redeemCredit("saldo-1", null)
        }
        coVerify(exactly = 4) { v.repo.redeemCredit(any(), any()) }
    }

    // Codex código r14: con un doble toque en «Sí» y otra pregunta recién llegada, el segundo confirmaba un movimiento que nadie había leído.
    @Test
    fun `P1 el si es sobre la pregunta que se leyo, aunque ya haya llegado otra`() = runTest {
        val v = ventana(pregunta.copy(ultimo = "mov-2"), pregunta.copy(ultimo = "mov-2"))
        v.canjear()
        advanceUntilIdle()
        v.siEsOtro(pregunta)
        advanceUntilIdle()
        coVerify(exactly = 1) { v.repo.redeemCredit("saldo-1", "mov-1") }
        coVerify(exactly = 0) { v.repo.redeemCredit("saldo-1", "mov-2") }
    }

    // Codex código r8 #2: al reintentar se iba «No supimos si quedó» y volvía «Se descontará 1…», con el crédito ya descontado.
    @Test
    fun `P1 mientras se reintenta una duda, la ventana la sigue diciendo - lo demas se quita al tocar`() = runTest {
        for ((antes, mientras) in listOf(ResultadoDeCanje.SinConfirmar to ResultadoDeCanje.SinConfirmar, ResultadoDeCanje.SinRed to null)) {
            val v = ventana(antes, ResultadoDeCanje.Hecho)
            v.canjear()
            advanceUntilIdle()
            v.canjear()
            assertEquals(mientras, v.vm.ultimoCanje.value)
            advanceUntilIdle()
            assertEquals(1, v.cerradas)
        }
    }

    @Test
    fun `P1 un reintento que no sale por falta de red no quita la duda - el primero pudo quedar`() = runTest {
        val v = ventana(ResultadoDeCanje.SinConfirmar, ResultadoDeCanje.SinRed, ResultadoDeCanje.Hecho)
        repeat(2) {
            v.canjear()
            advanceUntilIdle()
            assertEquals(ResultadoDeCanje.SinConfirmar, v.vm.ultimoCanje.value)
        }
        v.canjear()
        advanceUntilIdle()
        assertEquals(1, v.cerradas)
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
