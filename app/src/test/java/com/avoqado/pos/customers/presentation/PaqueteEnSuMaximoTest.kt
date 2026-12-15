package com.avoqado.pos.customers.presentation

import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.SaldoDelCliente
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.articles.data.saldoDeRespuesta
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.data.PendingGrantQueue
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * hz:e681e423:D2: la ficha («Vender paquete») es una venta que la cajera cobra a mano ANTES de tocar «Ya cobré». Si la clienta
 * ya compró el máximo, el servidor rechaza la entrega con el dinero cobrado. Por eso se frena ANTES de cobrar: el paquete sale en
 * gris con «Ya compró el máximo», y mientras no se sabe (cargando o sin red) tampoco se deja vender uno que tiene máximo.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PaqueteEnSuMaximoTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before fun setup() { Dispatchers.setMain(testDispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val conMaximo = CreditPack(id = "bienvenida", maxPerCustomer = 1, active = true)
    private val sinMaximo = CreditPack(id = "diez-clases", maxPerCustomer = null, active = true)

    @Test
    fun `un paquete sin maximo siempre se vende, se sepa o no`() {
        assertNull(motivoParaNoVender(sinMaximo, enSuMaximo = null, sinRespuesta = false))
        assertNull(motivoParaNoVender(sinMaximo, enSuMaximo = null, sinRespuesta = true))
    }

    @Test
    fun `el que ya compro su maximo sale en gris`() {
        assertEquals("Ya compró el máximo", motivoParaNoVender(conMaximo, enSuMaximo = setOf("bienvenida"), sinRespuesta = false))
        assertNull(motivoParaNoVender(conMaximo, enSuMaximo = emptySet(), sinRespuesta = false))
    }

    @Test
    fun `P1 la lista de paquetes vieja no trae el maximo pero el saldo dice que ya lo compro - va en gris`() {
        // Codex r2 #6: la DUEÑA le puso máximo después de que esta caja bajó la lista; el saldo es más nuevo y manda.
        assertEquals("Ya compró el máximo", motivoParaNoVender(sinMaximo, enSuMaximo = setOf("diez-clases"), sinRespuesta = false))
    }

    @Test
    fun `con maximo y sin saber todavia no se vende`() {
        assertEquals("Revisando sus compras…", motivoParaNoVender(conMaximo, enSuMaximo = null, sinRespuesta = false))
        assertEquals(
            "No se pudo revisar si ya lo compró", // Codex r3 #6: también un 403 o un 500, no sólo sin red
            motivoParaNoVender(conMaximo, enSuMaximo = null, sinRespuesta = true),
        )
    }

    @Test
    fun `la respuesta del servidor nuevo trae los paquetes en su maximo`() {
        val saldo = saldoDeRespuesta("""{"success":true,"purchases":[],"packsAtLimit":["bienvenida"]}""")
        assertEquals(setOf("bienvenida"), saldo.paquetesEnSuMaximo)
    }

    @Test
    fun `un servidor viejo no manda el campo y se vende como hoy`() {
        val saldo = saldoDeRespuesta("""{"success":true,"purchases":[]}""")
        assertEquals(emptySet<String>(), saldo.paquetesEnSuMaximo)
    }

    private fun viewModel(repo: ArticlesRepository): CustomerCreditsViewModel {
        val roles: RoleManager = mockk()
        every { roles.canManageCustomers } returns true
        every { roles.canReadCreditPacks } returns true
        every { repo.creditPacks } returns MutableStateFlow(emptyList())
        every { repo.vaciarSiCambioLaSesion() } returns false
        return CustomerCreditsViewModel(repo, mockk<PendingGrantQueue>(relaxed = true), roles)
    }

    @Test
    fun `la ficha sabe cuales ya compro al cargar su saldo`() = runTest {
        val repo: ArticlesRepository = mockk()
        coEvery { repo.fetchCustomerCredits("cli-1", false) } returns SaldoDelCliente(emptyList(), setOf("bienvenida"))

        val vm = viewModel(repo)
        assertNull(vm.paquetesEnSuMaximo.value)
        vm.load("cli-1")
        advanceUntilIdle()

        assertEquals(setOf("bienvenida"), vm.paquetesEnSuMaximo.value)
    }

    @Test
    fun `sin red la ficha no sabe y lo dice`() = runTest {
        val repo: ArticlesRepository = mockk()
        coEvery { repo.fetchCustomerCredits("cli-1", false) } returns null

        val vm = viewModel(repo)
        vm.load("cli-1")
        advanceUntilIdle()

        assertNull(vm.paquetesEnSuMaximo.value)
        assertEquals(true, vm.loadError.value)
    }

    @Test
    fun `al abrir otra clienta se olvida lo de la anterior mientras carga`() = runTest {
        val repo: ArticlesRepository = mockk()
        coEvery { repo.fetchCustomerCredits("cli-1", false) } returns SaldoDelCliente(emptyList(), emptySet())
        coEvery { repo.fetchCustomerCredits("cli-2", false) } returns null

        val vm = viewModel(repo)
        vm.load("cli-1")
        advanceUntilIdle()
        assertEquals(emptySet<String>(), vm.paquetesEnSuMaximo.value)

        vm.load("cli-2")
        advanceUntilIdle()
        assertNull(vm.paquetesEnSuMaximo.value)
    }

    @Test
    fun `P1 la respuesta tardia de la clienta anterior no pinta a la nueva`() = runTest {
        // Codex r3 #5: CAJERA abre a Ana y enseguida a Beatriz; la respuesta de Ana llega DESPUÉS.
        val tardia = CompletableDeferred<SaldoDelCliente?>()
        val repo: ArticlesRepository = mockk()
        coEvery { repo.fetchCustomerCredits("ana", false) } coAnswers { tardia.await() }
        coEvery { repo.fetchCustomerCredits("beatriz", false) } returns SaldoDelCliente(emptyList(), emptySet())

        val vm = viewModel(repo)
        vm.load("ana")
        advanceUntilIdle()
        vm.load("beatriz")
        advanceUntilIdle()
        tardia.complete(SaldoDelCliente(emptyList(), setOf("bienvenida")))
        advanceUntilIdle()

        assertEquals(emptySet<String>(), vm.paquetesEnSuMaximo.value)
        assertEquals(false, vm.isLoading.value)
    }

    @Test
    fun `P1 abrir Vender vuelve a leer sus compras`() = runTest {
        // Codex r3 #4: la ficha se abrió antes de que la CLIENTA comprara en línea; al abrir «Vender» se lee otra vez.
        val repo: ArticlesRepository = mockk()
        coEvery { repo.fetchCustomerCredits("cli-1", false) } returnsMany listOf(
            SaldoDelCliente(emptyList(), emptySet()),
            SaldoDelCliente(emptyList(), setOf("bienvenida")),
        )
        coEvery { repo.fetchCreditPacks(any()) } returns Result.success(Unit)

        val vm = viewModel(repo)
        vm.load("cli-1")
        advanceUntilIdle()
        vm.abrirVenta("cli-1")
        advanceUntilIdle()

        assertEquals(setOf("bienvenida"), vm.paquetesEnSuMaximo.value)
    }
}
