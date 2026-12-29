package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.giftcards.data.CobrosLocalesDeLaCuenta
import com.avoqado.pos.payment.presentation.QuitarDescuentoViewModel
import com.avoqado.pos.payment.presentation.TextosDeQuitarDescuento
import com.avoqado.pos.payment.presentation.automaticoDe
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.TableServiceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import com.avoqado.pos.orders.data.model.OrderDetail as Pedido

/** hz:2eb4740a:D15 · «Quitar descuento» en la cuenta de una cita: sale esa fila y sólo esa, y tras una duda manda lo que diga la cuenta. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class QuitarDescuentoDeLaCuentaTest {
    private val reloj = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(reloj)

    private val martes = AppliedOrderDiscount(id = "d-1", name = "Martes de corte", amount = 60.0, itemId = "i-1", isAutomatic = true)
    private fun leida(discounts: List<AppliedOrderDiscount> = listOf(martes)) = OrderDetail(id = "o1", discounts = discounts)
    private fun http(codigo: Int, cuerpo: String = "{}") = HttpException(Response.error<Any>(codigo, cuerpo.toResponseBody()))

    private val sesion = MutableStateFlow(1L)
    private val permisos = mutableSetOf("orders:update")
    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "v1"
        every { generacionDeSesion } returns sesion
        every { venuePermissions } answers { permisos.toList() }
    }
    private var conPlan = true
    private val planes = mockk<PlanManager>(relaxed = true) { every { hasFeature("TABLE_SERVICE") } answers { conPlan } }
    private val repo = mockk<TableServiceRepository>()
    /** Un cobro de esta caja que el SERVIDOR todavía no conoce; null = no se pudo leer. */
    private var cobroSinSubir: Boolean? = false
    private val cobrosLocales = mockk<CobrosLocalesDeLaCuenta> { coEvery { hayPendiente("v1", "o1") } answers { cobroSinSubir ?: throw IOException("disco") } }
    private fun vm() = QuitarDescuentoViewModel(repo, storage, planes, mockk(relaxed = true), cobrosLocales)
    private fun contesta(respuesta: suspend () -> Result<Unit>) = coEvery { repo.quitarDescuentoDesdeCuentas("v1", "o1", "d-1", 1L) } coAnswers { respuesta() }
    private fun alReleer(cuenta: OrderDetail?) = coEvery { repo.cuentaEnSegundoPlano("v1", "o1") } returns cuenta
    private fun QuitarDescuentoViewModel.mandar() = apply { abrir("o1", martes); quitar() }

    @Test fun `sale bajo su producto, solo en la cuenta de una cita sin cobrar y solo el que entro solo`() {
        val json = Json { ignoreUnknownKeys = true }
        fun cuenta(acepta: String, fila: String) = json.decodeFromString<Pedido>("""{"id":"o1"$acepta,"discounts":[{"id":"d-1","name":"Martes","amount":60$fila}]}""")
        val suya = ""","itemId":"i-1","isAutomatic":true"""
        assertEquals("d-1", cuenta(""","aceptaProductos":true""", suya).automaticoDe("i-1")?.id)
        assertNull("otro producto", cuenta(""","aceptaProductos":true""", suya).automaticoDe("i-2"))
        assertNull("puesto a mano", cuenta(""","aceptaProductos":true""", ""","itemId":"i-1","isAutomatic":false""").automaticoDe("i-1"))
        assertNull("ya cobrada u otra venta", cuenta(""","aceptaProductos":false""", suya).automaticoDe("i-1"))
        assertNull("SERVIDOR viejo", cuenta("", "").automaticoDe("i-1"))
        assertNull("la copia sin red", Pedido(id = "o1", aceptaProductos = true).automaticoDe("i-1"))
    }

    @Test fun `en gris dice por que, y sin el permiso no se apaga`() {
        assertNull(vm().porQueNo(enLinea = true))
        assertEquals("Sin conexión: para quitar el descuento necesitas internet", vm().porQueNo(enLinea = false))
        permisos.clear()
        assertNull("el PIN del gerente se pide al mandarlo", vm().porQueNo(enLinea = true))
        conPlan = false
        assertTrue(vm().porQueNo(enLinea = true)!!.startsWith("Incluido en el Plan"))
    }

    @Test fun `P1 quita esa fila una sola vez, y lo dice cuando la cuenta ya se ve al dia`() = runTest(reloj) {
        val respuesta = CompletableDeferred<Result<Unit>>()
        contesta { respuesta.await() }
        val m = vm().mandar(); runCurrent()
        m.quitar(); m.cerrar(); m.abrir("o1", martes); runCurrent()
        assertTrue("un segundo toque no manda otro y no se cierra", m.estado.value!!.enviando)
        respuesta.complete(Result.success(Unit)); runCurrent()
        assertTrue(m.estado.value!!.hecho)
        assertNull("con el total viejo a la vista no se dice nada", m.quitado.value)
        m.cuentaAlDia()
        assertNull(m.estado.value)
        assertEquals(QuitarDescuentoViewModel.Quitado("o1", alDia = true), m.quitado.value)
        coVerify(exactly = 1) { repo.quitarDescuentoDesdeCuentas(any(), any(), any(), any()) }
        coVerify(exactly = 0) { repo.cuentaEnSegundoPlano(any(), any()) }
    }

    @Test fun `sin poder releer la de atras, a los 5 s se dice de todos modos`() = runTest(reloj) {
        contesta { Result.success(Unit) }
        val m = vm().mandar(); advanceTimeBy(4_999); runCurrent()
        assertNull(m.quitado.value)
        advanceUntilIdle()
        assertEquals("y que el total de atrás es el de antes", QuitarDescuentoViewModel.Quitado("o1", alDia = false), m.quitado.value)
    }

    @Test fun `P1 dos seguidos - la espera del primero no cierra ni dice nada del segundo`() = runTest(reloj) {
        val facial = AppliedOrderDiscount(id = "d-2", name = "Martes de facial", amount = 40.0, itemId = "i-2", isAutomatic = true)
        contesta { Result.success(Unit) }
        coEvery { repo.quitarDescuentoDesdeCuentas("v1", "o1", "d-2", 1L) } returns Result.success(Unit)
        val m = vm().mandar(); advanceTimeBy(1_000); runCurrent()
        m.cuentaAlDia(); m.avisoDicho()
        advanceTimeBy(2_000); m.abrir("o1", facial); m.quitar()
        advanceTimeBy(2_500); runCurrent()
        assertEquals("ya pasaron los 5 s del primero", "d-2", m.estado.value?.descuento?.id)
        assertNull(m.quitado.value)
        m.cuentaAlDia()
        assertEquals(QuitarDescuentoViewModel.Quitado("o1", alDia = true), m.quitado.value)
    }

    @Test fun `P1 si entra otra persona mientras se lee la cola, sale con la sesion de quien lo toco`() = runTest(reloj) {
        val cola = CompletableDeferred<Boolean>()
        coEvery { cobrosLocales.hayPendiente("v1", "o1") } coAnswers { cola.await() }
        contesta { Result.success(Unit) }
        vm().mandar(); runCurrent()
        sesion.value = 2; runCurrent()
        cola.complete(false); advanceUntilIdle()
        coVerify(exactly = 1) { repo.quitarDescuentoDesdeCuentas("v1", "o1", "d-1", 1L) }
    }

    @Test fun `D14 con un cobro de esta caja sin subir, o sin poder leerlo, no sale`() = runTest(reloj) {
        for (pendiente in listOf(true, null)) {
            cobroSinSubir = pendiente
            val m = vm().mandar(); advanceUntilIdle()
            assertEquals(TextosDeQuitarDescuento.COBRO_SIN_SUBIR, m.estado.value!!.aviso)
            assertFalse(m.estado.value!!.enviando)
        }
        coVerify(exactly = 0) { repo.quitarDescuentoDesdeCuentas(any(), any(), any(), any()) }
    }

    @Test fun `P1 se perdio la respuesta o lo quito otra caja - si la cuenta ya no lo trae, quedo`() = runTest(reloj) {
        alReleer(leida(emptyList()))
        for (error in listOf(IOException("se cortó"), http(404), http(503))) {
            contesta { Result.failure(error) }
            val m = vm().mandar(); advanceUntilIdle()
            assertNull(m.estado.value)
            assertEquals("o1", m.quitado.value?.orderId)
        }
    }

    @Test fun `P1 en duda lo dice, y el siguiente toque manda la misma fila`() = runTest(reloj) {
        var veces = 0
        contesta { if (veces++ == 0) Result.failure(IOException("se cortó")) else Result.success(Unit) }
        alReleer(leida())
        val m = vm().mandar(); advanceUntilIdle()
        assertEquals("No sabemos si se quitó. Tócalo otra vez: no se quita dos veces.", m.estado.value!!.aviso)
        m.quitar(); advanceUntilIdle()
        coVerify(exactly = 2) { repo.quitarDescuentoDesdeCuentas("v1", "o1", "d-1", 1L) }
        assertEquals("o1", m.quitado.value?.orderId)
    }

    @Test fun `en duda, un no al segundo toque solo cuenta si se pudo leer la cuenta`() = runTest(reloj) {
        var veces = 0
        contesta { Result.failure(if (veces++ == 0) IOException("se cortó") else http(403)) }
        alReleer(null)
        val m = vm().mandar(); advanceUntilIdle()
        m.quitar(); advanceUntilIdle()
        assertEquals(TextosDeQuitarDescuento.EN_DUDA, m.estado.value!!.aviso)
        alReleer(leida())
        m.quitar(); advanceUntilIdle()
        assertTrue("sigue en la cuenta: ya consta que no", m.estado.value!!.aviso != TextosDeQuitarDescuento.EN_DUDA)
    }

    @Test fun `P1 el SERVIDOR colgado - a los 15 s se deja de esperar, y sin poder releer sigue en duda`() = runTest(reloj) {
        contesta { awaitCancellation() }
        coEvery { repo.cuentaEnSegundoPlano("v1", "o1") } coAnswers { awaitCancellation() }
        val m = vm().mandar(); advanceUntilIdle()
        assertEquals(20_000L, testScheduler.currentTime)
        assertEquals(TextosDeQuitarDescuento.EN_DUDA, m.estado.value!!.aviso)
    }

    @Test fun `P1 sin el permiso, el gerente tiene su tiempo para teclear el PIN`() = runTest(reloj) {
        permisos.clear()
        contesta { delay(90_000); Result.success(Unit) }
        val m = vm().mandar(); advanceUntilIdle()
        assertEquals("o1", m.quitado.value?.orderId)
    }

    @Test fun `el no del SERVIDOR se dice con su motivo, y se puede volver a intentar`() = runTest(reloj) {
        alReleer(leida())
        for ((error, texto) in listOf(
            http(409, """{"message":"x","code":"ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE"}""") to "Hay un cobro con tarjeta en curso para esta cuenta: cancélalo o espera a que termine.",
            http(400, """{"message":"No se puede modificar una orden ya pagada"}""") to "No se puede modificar una orden ya pagada",
            http(422, "<html>") to TextosDeQuitarDescuento.NO_SE_PUDO,
            java.net.UnknownHostException("sin red") to TextosDeQuitarDescuento.SIN_RED,
        )) {
            contesta { Result.failure(error) }
            val m = vm().mandar(); advanceUntilIdle()
            assertEquals(texto, m.estado.value!!.aviso)
            assertFalse(m.estado.value!!.enviando)
        }
    }

    @Test fun `si entra otra persona con la ventana abierta, se cierra y no se le dice nada`() = runTest(reloj) {
        val respuesta = CompletableDeferred<Result<Unit>>()
        contesta { respuesta.await() }
        val m = vm().mandar(); runCurrent()
        sesion.value = 2; runCurrent()
        respuesta.complete(Result.success(Unit)); advanceUntilIdle()
        assertNull(m.estado.value)
        assertNull(m.quitado.value)
    }
}
