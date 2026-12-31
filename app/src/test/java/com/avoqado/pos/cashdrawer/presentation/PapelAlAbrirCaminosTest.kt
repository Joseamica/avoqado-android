package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.data.AperturaNoGuardada
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo
import com.avoqado.pos.cashdrawer.data.PapelDeApertura
import com.avoqado.pos.cashdrawer.data.PedidoDelPapel
import com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo
import com.avoqado.pos.cashdrawer.data.PuertaDelCobro
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.domain.DecisionDeCaja
import com.avoqado.pos.cashdrawer.haceMinutos
import com.avoqado.pos.cashdrawer.sesionLocal
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** hz:308c6202:D1 — los dos caminos que abren la caja («Caja» y un cobro) le pasan al papel la caja YA guardada y lo que contó. */
@OptIn(ExperimentalCoroutinesApi::class)
class PapelAlAbrirCaminosTest {
    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())

    private val pedido = PedidoDelPapel(imprimir = true, conteo = ConteoDeEfectivo().con(PiezaDeEfectivo.BILLETE_500, 1))
    private val guardada = sesionLocal("local-1", openedAt = haceMinutos(0), startingAmountCents = 50_000)
    private val papel = mockk<PapelDeApertura>(relaxed = true)
    private val repo = mockk<CashDrawerRepository>(relaxed = true)

    private fun pantalla() = CashDrawerViewModel(
        repository = repo, printerService = mockk(relaxed = true), roleManager = mockk(relaxed = true), tpvSettingsRepository = mockk(relaxed = true),
        conectividad = mockk(relaxed = true), permissionOverrideRepository = mockk(relaxed = true), comprobantes = mockk(relaxed = true),
        secureStorage = mockk(relaxed = true), papelDeApertura = papel,
    )

    @Test
    fun `desde Caja el papel sale en cuanto la caja queda guardada, sin esperar al servidor`() {
        val servidor = CompletableDeferred<CashDrawerSessionEntity>()
        coEvery { repo.openSession(50_000, any()) } coAnswers { secondArg<suspend (CashDrawerSessionEntity) -> Unit>()(guardada); servidor.await() }

        pantalla().openSession(50_000, pedido)

        verify(exactly = 1) { papel.alAbrir(guardada, pedido) }
        servidor.complete(guardada)
        verify(exactly = 1) { papel.alAbrir(any(), any()) }
    }

    @Test
    fun `desde Caja, si la apertura no se guardo no hay papel`() {
        coEvery { repo.openSession(any(), any()) } throws AperturaNoGuardada()
        pantalla().openSession(50_000, pedido)
        verify(exactly = 0) { papel.alAbrir(any(), any()) }
    }

    @Test
    fun `desde un cobro la puerta lo pide despues de guardar, y si no se guardo no`() = runTest {
        val puerta = PuertaDelCobro(repo, mockk(relaxed = true), papel)
        coEvery { repo.abrirSinEsperarAlServidor(50_000) } returns guardada
        puerta.abrir(50_000, pedido)
        verify(exactly = 1) { papel.alAbrir(guardada, pedido) }

        coEvery { repo.abrirSinEsperarAlServidor(any()) } throws AperturaNoGuardada()
        assertTrue(runCatching { puerta.abrir(50_000, pedido) }.isFailure)
        verify(exactly = 1) { papel.alAbrir(any(), any()) }
    }

    @Test
    fun `la hoja del cobro trae el interruptor como lo dejo este aparato y le pasa a la puerta lo que conto`() = runTest {
        val puerta = mockk<PuertaDelCobro>(relaxed = true)
        coEvery { puerta.revisar() } returns PuertaDelCobro.Revision("PRINCIPAL", DecisionDeCaja.PedirAbrir("Caja principal"))
        coEvery { puerta.efectivoAntesDeAbrir() } returns null
        every { puerta.imprimeAlAbrir() } returns true
        val hoja = HojaDeAbrirCaja(puerta, this)

        hoja.revisar("venta") {}
        runCurrent()
        assertEquals(true, (hoja.estado.value as HojaDeAbrirCaja.Estado.Pidiendo).imprimir)
        hoja.abrir(50_000, pedido)
        runCurrent()

        coVerify(exactly = 1) { puerta.abrir(50_000, pedido) }
    }
}
