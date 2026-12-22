package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.cashdrawer.data.PuertaDelCobro
import com.avoqado.pos.cashdrawer.domain.DecisionDeCaja
import com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * vc-r3-final #4 (hz:de3ca3e4:D1): la CAJERA tiene $500 de fondo y $326 ya cobrados antes de abrir. Con la consulta lenta, la hoja
 * «Abrir caja» no deja abrir hasta saber esos $326: si no, capturaba $826 como fondo y el corte marcaba -$326.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HojaDeAbrirCajaRevisandoTest {

    private val antes = EfectivoAntesDeAbrir(32_600, 1_796_483_460_000L)

    private fun puerta(respuesta: suspend () -> EfectivoAntesDeAbrir?) = mockk<PuertaDelCobro>().also { p ->
        coEvery { p.revisar() } returns PuertaDelCobro.Revision("PRINCIPAL", DecisionDeCaja.PedirAbrir("Caja principal"))
        coEvery { p.efectivoAntesDeAbrir() } coAnswers { respuesta() }
        coEvery { p.abrir(any()) } just runs
    }

    @Test
    fun `con la consulta lenta no se puede abrir antes de que aparezca la linea`() = runTest {
        val puerta = puerta { delay(3_000); antes }
        val hoja = HojaDeAbrirCaja(puerta, this)
        var siguio = 0

        assertNull(hoja.revisar("apertura-1") { siguio++ })
        runCurrent()
        val revisando = hoja.estado.value as HojaDeAbrirCaja.Estado.Pidiendo
        assertTrue("el botón dice «Revisando…»", revisando.revisando)
        assertNull(revisando.antes)

        hoja.abrir(82_600)
        runCurrent()
        coVerify(exactly = 0) { puerta.abrir(any()) }
        assertEquals(0, siguio)

        advanceTimeBy(3_001)
        val lista = hoja.estado.value as HojaDeAbrirCaja.Estado.Pidiendo
        assertFalse(lista.revisando)
        assertEquals("ya se sabe lo cobrado antes: la hoja pinta su línea y «Fondo (sin los …)»", antes, lista.antes)

        hoja.abrir(50_000)
        advanceUntilIdle()
        coVerify(exactly = 1) { puerta.abrir(50_000) }
        assertEquals("la venta sigue sola", 1, siguio)
    }

    @Test
    fun `sin nada cobrado antes la hoja se habilita sin linea`() = runTest {
        val puerta = puerta { null }
        val hoja = HojaDeAbrirCaja(puerta, this)
        hoja.revisar("apertura-1") {}
        runCurrent()
        val lista = hoja.estado.value as HojaDeAbrirCaja.Estado.Pidiendo
        assertFalse(lista.revisando)
        assertNull(lista.antes)
    }

    /**
     * Salida A (r2 #3): la **CAJERA** toca «Cobrar $80» → le sale «Abrir caja» porque su foto decía «cerrada» → mientras la hoja dice
     * «Revisando…», `/current` trae que el **GERENTE** ya la abrió en otro aparato → la hoja se cierra sola y el cobro sigue, sin abrir
     * otra gaveta.
     */
    @Test
    fun `si current dice que ya esta abierta la hoja se cierra sola y el cobro sigue`() = runTest {
        val puerta = puerta { null }
        var vueltas = 0
        coEvery { puerta.revisar() } coAnswers {
            vueltas++
            PuertaDelCobro.Revision("PRINCIPAL", if (vueltas == 1) DecisionDeCaja.PedirAbrir("Caja principal") else DecisionDeCaja.Pasa)
        }
        val hoja = HojaDeAbrirCaja(puerta, this)
        var siguio = 0

        hoja.revisar("apertura-1") { siguio++ }
        advanceUntilIdle()

        assertNull("la hoja se cerró sola", hoja.estado.value)
        assertEquals("el cobro siguió", 1, siguio)
        coVerify(exactly = 0) { puerta.abrir(any()) }
    }

    @Test
    fun `si la consulta se cuelga el cinturon habilita el boton sin linea`() = runTest {
        val nunca = CompletableDeferred<EfectivoAntesDeAbrir?>()
        val puerta = puerta { nunca.await() }
        val hoja = HojaDeAbrirCaja(puerta, this)
        hoja.revisar("apertura-1") {}
        advanceTimeBy(HojaDeAbrirCaja.TOPE_DE_LA_REVISION_MS - 1)
        assertTrue((hoja.estado.value as HojaDeAbrirCaja.Estado.Pidiendo).revisando)
        advanceTimeBy(2)
        assertFalse((hoja.estado.value as HojaDeAbrirCaja.Estado.Pidiendo).revisando)
    }

    /** hz:nube0000:nadb8e1e: la hoja del cobro también vuelve a preguntar al abrir: con un importe viejo el corte firmaba un faltante falso. */
    @Test
    fun `si lo cobrado antes cambio mientras contaba lo dice y no abre`() = runTest {
        var dice = antes
        val puerta = puerta { dice }
        val hoja = HojaDeAbrirCaja(puerta, this)
        var siguio = 0
        hoja.revisar("apertura-1") { siguio++ }
        advanceUntilIdle()

        dice = antes.copy(cents = 40_000)
        hoja.abrir(50_000)
        advanceUntilIdle()
        val lista = hoja.estado.value as HojaDeAbrirCaja.Estado.Pidiendo
        assertEquals(dice, lista.antes)
        assertEquals("Lo cobrado antes de abrir cambió. Revisa el fondo y toca «Abrir caja» otra vez.", lista.error)
        assertFalse(lista.abriendo)
        coVerify(exactly = 0) { puerta.abrir(any()) }

        hoja.abrir(42_600)
        advanceUntilIdle()
        coVerify(exactly = 1) { puerta.abrir(42_600) }
        assertEquals("la venta sigue sola", 1, siguio)
    }
}
