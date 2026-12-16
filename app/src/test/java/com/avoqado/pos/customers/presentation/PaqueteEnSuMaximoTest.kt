package com.avoqado.pos.customers.presentation

import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.SaldoDelCliente
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.articles.data.saldoDeRespuesta
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.data.PendingGrantQueue
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun viewModel(repo: ArticlesRepository, puedeVerPaquetes: Boolean = true): CustomerCreditsViewModel {
        val roles: RoleManager = mockk()
        every { roles.canManageCustomers } returns true
        every { roles.canReadCreditPacks } returns puedeVerPaquetes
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

        assertEquals(MaximoDeLaClienta("cli-1", setOf("bienvenida")), vm.paquetesEnSuMaximo.value)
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
        assertEquals(MaximoDeLaClienta("cli-1", emptySet()), vm.paquetesEnSuMaximo.value)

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

        assertEquals(MaximoDeLaClienta("beatriz", emptySet()), vm.paquetesEnSuMaximo.value)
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

        assertEquals(MaximoDeLaClienta("cli-1", setOf("bienvenida")), vm.paquetesEnSuMaximo.value)
    }

    @Test
    fun `P1 sin red la lista de paquetes no queda como leida, y al reintentar si`() = runTest {
        val repo: ArticlesRepository = mockk()
        coEvery { repo.fetchCustomerCredits("cli-1", false) } returns null
        coEvery { repo.fetchCreditPacks(any()) } returnsMany listOf(Result.failure(java.io.IOException("sin red")), Result.success(Unit))

        val vm = viewModel(repo)
        assertEquals(CustomerCreditsViewModel.Lista.CARGANDO, vm.lista.value)
        vm.abrirVenta("cli-1")
        advanceUntilIdle()
        assertEquals(CustomerCreditsViewModel.Lista.FALLO, vm.lista.value)

        vm.abrirVenta("cli-1")
        advanceUntilIdle()
        assertEquals(CustomerCreditsViewModel.Lista.LEIDA, vm.lista.value)
    }

    @Test
    fun `P1 Codex r1 #5 - la lectura anterior de la lista que llega tarde no pisa a la nueva`() = runTest {
        val tardia = CompletableDeferred<Result<Unit>>()
        val repo: ArticlesRepository = mockk()
        coEvery { repo.fetchCustomerCredits("cli-1", false) } returns SaldoDelCliente(emptyList(), emptySet())
        var vez = 0
        coEvery { repo.fetchCreditPacks(any()) } coAnswers {
            // Como la red de verdad: cancelar la lectura no detiene la petición, que contesta su fallo después.
            if (vez++ == 0) withContext(NonCancellable) { tardia.await() } else Result.success(Unit)
        }

        val vm = viewModel(repo)
        vm.abrirVenta("cli-1")
        advanceUntilIdle()
        vm.abrirVenta("cli-1")
        advanceUntilIdle()
        tardia.complete(Result.failure(java.io.IOException("tarde")))
        advanceUntilIdle()

        assertEquals(CustomerCreditsViewModel.Lista.LEIDA, vm.lista.value)
    }

    @Test
    fun `P1 Codex r1 #4 - sin permiso de ver paquetes no se da por leida`() = runTest {
        val repo: ArticlesRepository = mockk()
        coEvery { repo.fetchCustomerCredits("cli-1", false) } returns null

        val vm = viewModel(repo, puedeVerPaquetes = false)
        vm.abrirVenta("cli-1")
        advanceUntilIdle()

        assertEquals(CustomerCreditsViewModel.Lista.SIN_PERMISO, vm.lista.value)
    }

    @Test
    fun `P1 Codex r4 #2 - la lectura cancelada no se vuelve sin respuesta ni escribe nada`() = runBlocking {
        // CAJERA abre la ficha y enseguida «Vender paquete»: la primera lectura se cancela. Antes el repositorio la convertía en
        // null («No se pudo revisar») y esa corrutina todavía escribía encima de la respuesta buena.
        val llamada = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val ok = Response.Builder()
            .request(Request.Builder().url("http://localhost/").build())
            .protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("""{"success":true,"purchases":[],"packsAtLimit":[]}""".toResponseBody("application/json".toMediaType()))
            .build()
        val lento = mockk<OkHttpClient> {
            every { newCall(any()) } returns mockk<Call> { every { execute() } answers { llamada.countDown(); soltar.await(); ok } }
        }
        val storage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" }
        val repo = ArticlesRepository(storage, lento, mockk(relaxed = true))

        var escribio = false
        val carga = launch(Dispatchers.Default) {
            repo.fetchCustomerCredits("ana")
            escribio = true
        }
        llamada.await()
        carga.cancel()
        soltar.countDown()
        carga.join()

        assertFalse(escribio)
    }

    @Test
    fun `P1 Codex r4 #3 - lo que se sabe de Ana no decide si se le vende a Beatriz`() {
        val deAna = MaximoDeLaClienta("ana", emptySet())
        assertEquals("Revisando sus compras…", motivoEnLaFicha(conMaximo, "beatriz", deAna, falloLaCarga = false))
        assertNull(motivoEnLaFicha(conMaximo, "ana", deAna, falloLaCarga = false))
        assertNull(motivoEnLaFicha(sinMaximo, "beatriz", deAna, falloLaCarga = false))
    }

    @Test
    fun `P1 Codex r4 #3 - el canje de Ana que termina despues no vuelve a cargar a Ana encima de Beatriz`() = runTest {
        val canje = CompletableDeferred<Boolean>()
        val repo: ArticlesRepository = mockk()
        coEvery { repo.redeemCredit("saldo-ana") } coAnswers { canje.await() }
        coEvery { repo.fetchCustomerCredits("ana", false) } returns SaldoDelCliente(emptyList(), setOf("bienvenida"))
        coEvery { repo.fetchCustomerCredits("beatriz", false) } returns SaldoDelCliente(emptyList(), emptySet())

        val vm = viewModel(repo)
        vm.load("ana")
        advanceUntilIdle()
        vm.redeem("saldo-ana", "ana")
        advanceUntilIdle()
        vm.load("beatriz")
        advanceUntilIdle()
        canje.complete(true)
        advanceUntilIdle()

        assertEquals(MaximoDeLaClienta("beatriz", emptySet()), vm.paquetesEnSuMaximo.value)
        coVerify(exactly = 1) { repo.fetchCustomerCredits("ana", false) }
    }

    @Test
    fun `P1 Codex r4 #5 - el servidor no pudo revisar el maximo - no se vende uno con maximo y lo dice`() {
        val saldo = saldoDeRespuesta("""{"success":true,"purchases":[],"packsAtLimitUnknown":true}""")
        assertNull(saldo.paquetesEnSuMaximo)

        val sinRevisar = MaximoDeLaClienta("ana", saldo.paquetesEnSuMaximo)
        assertEquals("No se pudo revisar si ya lo compró", motivoEnLaFicha(conMaximo, "ana", sinRevisar, falloLaCarga = false))
        // Codex r5 #3: la copia de los paquetes puede no saber que la DUEÑA le acaba de poner máximo; sin revisar, no se vende ninguno.
        assertEquals("No se pudo revisar si ya lo compró", motivoEnLaFicha(sinMaximo, "ana", sinRevisar, falloLaCarga = false))
    }

    @Test
    fun `P1 Codex r5 #2 - la lectura cancelada que termina con error de red no se vuelve sin respuesta`() = runBlocking {
        // La llamada de OkHttp sigue corriendo tras cancelar; si termina con un error de red, antes se volvía null y escribía.
        val llamada = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val lento = mockk<OkHttpClient> {
            every { newCall(any()) } returns mockk<Call> {
                every { execute() } answers { llamada.countDown(); soltar.await(); throw java.io.IOException("se cayó la red") }
            }
        }
        val storage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" }
        val repo = ArticlesRepository(storage, lento, mockk(relaxed = true))

        var escribio = false
        val carga = launch(Dispatchers.Default) {
            repo.fetchCustomerCredits("ana")
            escribio = true
        }
        llamada.await()
        carga.cancel()
        soltar.countDown()
        carga.join()

        assertFalse(escribio)
    }

    @Test
    fun `P1 hz-1f4cd856 Codex r3 #3 - la lista que pidio Articulos y llega tarde no borra el paquete que ya se ve`() = runBlocking {
        val primeraEnCamino = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val vez = java.util.concurrent.atomic.AtomicInteger()
        fun respuesta(cuerpo: String) = Response.Builder().request(Request.Builder().url("http://x/").build()).protocol(Protocol.HTTP_1_1)
            .code(200).message("OK").body(cuerpo.toResponseBody("application/json".toMediaType())).build()
        val red = mockk<OkHttpClient> {
            every { newCall(any()) } returns mockk<Call> {
                every { execute() } answers {
                    if (vez.getAndIncrement() == 0) {
                        primeraEnCamino.countDown(); soltar.await(); respuesta("""{"success":true,"data":[]}""")
                    } else {
                        respuesta("""{"success":true,"data":[{"id":"diez","name":"10 clases","price":500.0}]}""")
                    }
                }
            }
        }
        val storage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" }
        val repo = ArticlesRepository(storage, red, mockk(relaxed = true))

        val deArticulos = launch(Dispatchers.Default) { repo.fetchCreditPacks() }
        primeraEnCamino.await()
        repo.fetchCreditPacks()
        assertEquals(listOf("diez"), repo.creditPacks.value.map { it.id })
        soltar.countDown()
        deArticulos.join()

        assertEquals(listOf("diez"), repo.creditPacks.value.map { it.id })
    }

    // Codex r7 #1: la confirmación se abrió con la copia vieja del paquete (sin máximo); luego llegó el catálogo con máximo 1.
    // El aviso de la confirmación usa la copia más nueva, igual que la fila.
    @Test
    fun `P1 la confirmacion revisa el paquete con la copia mas nueva del catalogo`() {
        val vieja = CreditPack(id = "bienvenida", name = "Bienvenida", maxPerCustomer = null, active = true)
        val nueva = vieja.copy(maxPerCustomer = 1)
        assertEquals(
            "No se pudo revisar si ya lo compró",
            motivoDeLaConfirmacion(vieja, listOf(nueva), "ana", maximo = null, falloLaCarga = true),
        )
        assertEquals("Revisando sus compras…", motivoDeLaConfirmacion(vieja, listOf(nueva), "ana", maximo = null, falloLaCarga = false))
        // Si el paquete ya no viene en la lista, se revisa con el que tenía abierto.
        assertEquals(null, motivoDeLaConfirmacion(vieja, emptyList(), "ana", maximo = null, falloLaCarga = true))
    }
}
