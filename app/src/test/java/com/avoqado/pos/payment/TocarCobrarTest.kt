package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.data.CobrosLocalesDeLaCuenta
import com.avoqado.pos.payment.domain.DineroConocido
import com.avoqado.pos.payment.presentation.CobroDeCuentaViewModel
import com.avoqado.pos.payment.presentation.CobroDeCuentaViewModel.ToqueDeCobrar
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.TableServiceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** El toque de «Cobrar $X» en una cuenta abierta: sólo abre un cobro de $X, y ese cobro no lo mueve ninguna consulta posterior. */
@OptIn(ExperimentalCoroutinesApi::class)
class TocarCobrarTest {
    private fun cuenta(faltan: Int) = OrderDetail("o", esDeMesa = false, total = 100.0, preBillBalance = PreBillBalance(10_000, 10_000 - faltan, faltan, 0))
    private val storage = mockk<SecureStorage> { every { venueId } returns "a" }
    private val repo = mockk<TableServiceRepository>()
    private val locales = mockk<CobrosLocalesDeLaCuenta> {
        coEvery { hayPendiente("a", "o") } returns false
        coEvery { dineroConocido("a", "o") } returns DineroConocido.NADA
    }
    private val m = CobroDeCuentaViewModel(repo, storage, mockk<ConnectivityMonitor>(), mockk(relaxed = true) { every { hasVenuePermission(any()) } returns true }, mockk(relaxed = true), locales)
    private fun elServidorDice(vararg respuestas: Result<OrderDetail>) { coEvery { repo.getOrderDetail("a", "o") } returnsMany respuestas.toList() }

    @Test fun `si sigue debiendo lo que decia el boton abre el cobro`() = runTest {
        elServidorDice(Result.success(cuenta(8_000)))
        assertEquals(ToqueDeCobrar(aviso = null), m.tocarCobrar("o", 8_000, false))
        assertEquals(cuenta(8_000), m.cobroAbierto.value?.cuenta)
    }

    @Test fun `si otra caja abono no abre el cobro y dice cuanto faltaba`() = runTest {
        elServidorDice(Result.success(cuenta(6_000)))
        assertEquals(ToqueDeCobrar("La cuenta cambió: antes faltaban $80.00."), m.tocarCobrar("o", 8_000, false))
        assertNull(m.cobroAbierto.value)
    }

    @Test fun `sin importe tocado solo ensena lo que falta`() = runTest {
        elServidorDice(Result.success(cuenta(8_000)))
        assertEquals(ToqueDeCobrar(aviso = null), m.tocarCobrar("o", null, false))
        assertNull(m.cobroAbierto.value)
    }

    @Test fun `si ya se pago no abre nada`() = runTest {
        elServidorDice(Result.success(cuenta(0).copy(paymentStatus = "PAID")))
        assertNull(m.tocarCobrar("o", 8_000, false))
        assertNull(m.cobroAbierto.value)
        assertNotNull(m.mensaje.value)
    }

    // Codex botones r1 #1, r2 #1 #2: una consulta atrasada quitaba las formas de pago o las reabría por otro importe.
    @Test fun `una consulta posterior no quita ni cambia el cobro abierto`() = runTest {
        elServidorDice(Result.success(cuenta(8_000)), Result.success(cuenta(5_000)))
        m.tocarCobrar("o", 8_000, false)
        m.ofertaParaCobrar("o")
        assertEquals(cuenta(5_000), m.detalle.value)
        assertEquals(cuenta(8_000), m.cobroAbierto.value?.cuenta)
    }

    @Test fun `dos toques mientras consulta son uno solo`() = runTest {
        val respuesta = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repo.getOrderDetail("a", "o") } coAnswers { respuesta.await() }
        val primero = async { m.tocarCobrar("o", 8_000, false) }
        runCurrent()
        assertNull(m.tocarCobrar("o", 8_000, false))
        respuesta.complete(Result.success(cuenta(8_000)))
        assertNotNull(primero.await())
        coVerify(exactly = 1) { repo.getOrderDetail("a", "o") }
        assertEquals(cuenta(8_000), m.cobroAbierto.value?.cuenta)
        assertEquals(false, m.abriendoCobro.value)
    }

    // Codex botones r5 #1 #2: cerró la ventana, o cobró en efectivo sin red, antes de que contestara el SERVIDOR.
    @Test fun `si la cajera ya salio, la respuesta que llega tarde no abre el cobro`() = runTest {
        val respuesta = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repo.getOrderDetail("a", "o") } coAnswers { respuesta.await() }
        val toque = async { m.tocarCobrar("o", 8_000, false) }
        runCurrent()
        m.cerrarCobro()
        respuesta.complete(Result.success(cuenta(8_000)))
        assertNull(toque.await())
        assertNull(m.cobroAbierto.value)
    }
}
