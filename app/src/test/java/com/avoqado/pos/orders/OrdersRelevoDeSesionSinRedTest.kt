package com.avoqado.pos.orders

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.orders.data.CopiaDeCuentas
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.model.OrderPage
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.presentation.OrdersViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException

/**
 * Relevo de sesión sin red (Codex código r4 #1). La copia sin red es de la sucursal y sólo trae pendientes, así que quien entra la
 * ve con las MISMAS reglas que sin relevo. Esta prueba fija el recorrido tal como lo hace develop (comprobado corriéndola contra
 * develop): la GERENTE deja «Completados» → la MESERA entra, abre «Todos» y toca «Completados» antes de la primera respuesta
 * (el gate la une a la de «Todos») → se cae internet.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OrdersRelevoDeSesionSinRedTest {
    @get:Rule val main = MainDispatcherRule()

    private val disco = mutableMapOf<String, PayloadCache.Cached>()
    private val cache = mockk<PayloadCache> {
        coEvery { loadDurable(any(), any()) } answers { disco["${firstArg<String>()}|${secondArg<String>()}"] }
        coEvery { saveDurable(any(), any(), any()) } answers {
            disco["${firstArg<String>()}|${secondArg<String>()}"] = PayloadCache.Cached(thirdArg(), 0)
        }
    }
    private val copia = CopiaDeCuentas(cache).also { it.ahora = { 1_000_000_000L }; it.io = Dispatchers.Unconfined }

    private var gen = 1L
    private val flujo = MutableStateFlow(gen)
    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns "v1"
        every { it.generacion } answers { gen }
        every { it.generacionDeSesion } returns flujo
    }
    private fun entra() { gen++; flujo.value = gen }

    private val pendiente = Json { ignoreUnknownKeys = true }.decodeFromString<OrderSummary>(
        """{"id":"A1","status":"PENDING","paymentStatus":"PENDING","source":"AVOQADO_ANDROID","esDeMesa":false,""" +
            """"createdAt":"2026-11-10T18:00:00Z","pagosCompletados":0,"saldoPendienteCents":6000}""",
    )
    private var retener = false
    private val retenida = CompletableDeferred<Unit>()
    private val repository = spyk(OrdersRepository(storage, OkHttpClient(), copia)).also { r ->
        coEvery { r.fetchOrders(any(), any(), any(), any()) } coAnswers {
            if (retener) {
                retenida.await()
                Result.failure(UnknownHostException("sin red"))
            } else {
                Result.success(OrderPage(listOf(pendiente), total = 1, page = 1, pageCount = 1))
            }
        }
    }
    private val vms = mutableListOf<OrdersViewModel>()
    private fun vm(): OrdersViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { kotlin.time.Duration.ZERO })
        return OrdersViewModel(repository, factory, mockk(relaxed = true), storage, mockk(relaxed = true)).also { vms += it }
    }

    @After fun cerrar() { vms.forEach { it.viewModelScope.cancel() } }

    private fun ids() = repository.orders.value.map { it.id }

    @Test fun `Todos y luego Completados antes de la primera respuesta - sin red se ve igual que en develop`() = runTest {
        repository.loadOrders(page = 1, search = null, status = null) // la gerente en «Todos»: A1 pendiente queda en la copia
        retener = true
        val gerente = vm()
        gerente.setStatusFilter("COMPLETED") // toca «Completados» y cierra «Pedidos» con la consulta en vuelo
        gerente.viewModelScope.cancel()

        entra()
        val mesera = vm()
        mesera.autoRefresh() // abre «Todos»
        mesera.setStatusFilter("COMPLETED") // y toca «Completados» antes de la primera respuesta

        repository.alPerderLaRed() // se cae internet
        val alCaer = ids()
        retenida.complete(Unit) // la consulta de «Todos» falla sin red
        runCurrent()

        assertEquals("al caer la red: la copia de la sucursal, como en develop", listOf("A1"), alCaer)
        assertEquals("al fallar la consulta: la copia, como en develop", listOf("A1"), ids())
    }
}
