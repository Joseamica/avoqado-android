package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_REJECTED
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RendirseRapido
import com.avoqado.pos.tables.data.AddItemsResponse
import com.avoqado.pos.tables.data.Aplicado
import com.avoqado.pos.tables.data.CuentaSeparada
import com.avoqado.pos.tables.data.DescuentoManualDeMesa
import com.avoqado.pos.tables.data.DesenlaceDelManual
import com.avoqado.pos.tables.data.OrderDetailsRequest
import com.avoqado.pos.tables.data.OrderDetailsResponse
import com.avoqado.pos.tables.data.Separada
import com.avoqado.pos.tables.data.SimpleSuccessResponse
import com.avoqado.pos.tables.data.SplitOrderData
import com.avoqado.pos.tables.data.SplitOrderRequest
import com.avoqado.pos.tables.data.SplitOrderResponse
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.UpdatedOrder
import io.mockk.coEvery
import io.mockk.coVerify
import java.net.SocketTimeoutException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

/**
 * hz:14c40593:D4 · «Separar cuenta» nace con llave: la cuenta nueva se llama igual por HTTP y por la cola, y nada de una cuenta se adelanta a
 * su separación. Pantalla, repositorio y cola reales sobre la «Mesa 4» ([mesa4]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SepararConLlaveTest {
    @get:Rule val main = MainDispatcherRule(StandardTestDispatcher())
    private val tablet = TabletaDePrueba()
    private val api = tablet.api
    private val espera = "Esta mesa tiene cambios sin sincronizar: espera a que se sincronicen."
    private val separacion = """{"orderId":"o1","itemRefs":[{"id":"i3"}],"newLocalOrderId":"k1"}"""
    private val deshacer = """{"orderId":"o1","sourceLocalOrderId":"k1","porCuenta":true,"deshacerSeparacion":true}"""

    @After fun apagar() = tablet.apagar()

    /** Con red, el SERVIDOR acepta todo lo que se le manda en directo. */
    private fun elServidorAceptaTodo() {
        coEvery { api.addOrderItems(SUCURSAL, any(), any()) } returns AddItemsResponse(data = UpdatedOrder("o1", 4))
        coEvery { api.applyOrderDiscount(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.applyManualOrderDiscount(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.compWholeOrder(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.applyServiceCharge(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.moveOrder(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.assignOrder(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } returns OrderDetailsResponse()
        coEvery { api.splitOrderBySeat(SUCURSAL, any()) } returns SimpleSuccessResponse()
    }

    /** Ninguna de las acciones de arriba salió por HTTP. */
    private fun nadaSalioEnDirecto() {
        coVerify(exactly = 0) { api.addOrderItems(any(), any(), any()) }
        coVerify(exactly = 0) { api.applyOrderDiscount(any(), any(), any()) }
        coVerify(exactly = 0) { api.applyManualOrderDiscount(any(), any(), any()) }
        coVerify(exactly = 0) { api.compWholeOrder(any(), any(), any()) }
        coVerify(exactly = 0) { api.applyServiceCharge(any(), any(), any()) }
        coVerify(exactly = 0) { api.moveOrder(any(), any(), any()) }
        coVerify(exactly = 0) { api.assignOrder(any(), any(), any()) }
        coVerify(exactly = 0) { api.updateOrderDetails(any(), any(), any()) }
        coVerify(exactly = 0) { api.splitOrderBySeat(any(), any()) }
    }

    // MARK: - La llave

    @Test fun `con red la separación manda la llave de la cuenta nueva y devuelve la cuenta creada`() = runTest {
        val pedidos = mutableListOf<SplitOrderRequest>()
        coEvery { api.splitOrder(SUCURSAL, "o1", capture(pedidos)) } returns SplitOrderResponse(data = SplitOrderData(CuentaSeparada("o2", "1002", 128.7, 3)))
        val separada = tablet.repo.splitOrder(SUCURSAL, "o1", listOf("i2", "i3"), "k1").getOrThrow()
        assertEquals(listOf(SplitOrderRequest(listOf("i2", "i3"), "k1")), pedidos)
        assertEquals(Separada(Aplicado.AHORA, CuentaSeparada("o2", "1002", 128.7, 3)), separada)
        // La cocina (#653): sigue anotado que la ORIGINAL se separó.
        assertEquals(listOf("SPLIT_ORDER ACKED"), tablet.enLaCola())
        assertEquals(json("""{"orderId":"o1"}"""), tablet.payload("SPLIT_ORDER"))
    }

    @Test fun `si se pierde la respuesta la cola reenvía la separación con la misma llave`() = runTest {
        coEvery { api.splitOrder(SUCURSAL, "o1", any()) } throws SocketTimeoutException()
        assertEquals(Separada(Aplicado.AL_SINCRONIZAR), tablet.repo.splitOrder(SUCURSAL, "o1", listOf("i2", "i3"), "k1").getOrThrow())
        assertEquals(listOf("SPLIT_ORDER PENDING"), tablet.enLaCola())
        assertEquals(json("""{"orderId":"o1","itemRefs":[{"id":"i2"},{"id":"i3"}],"newLocalOrderId":"k1"}"""), tablet.payload("SPLIT_ORDER"))
    }

    @Test fun `con el SERVIDOR mudo separar se rinde rápido como abrir mesa`() {
        val m = ApiService::class.java.methods.first { it.name == "splitOrder" }
        val headers = m.getAnnotation(retrofit2.http.Headers::class.java)?.value.orEmpty().toList()
        assertTrue("$headers", headers.any { it.startsWith(RendirseRapido.HEADER) })
    }

    @Test fun `un rechazo del SERVIDOR al separar se dice y no se encola`() = runTest {
        coEvery { api.splitOrder(SUCURSAL, "o1", any()) } throws HttpException(Response.error<Any>(409, "{}".toResponseBody("application/json".toMediaType())))
        val fallo = tablet.repo.splitOrder(SUCURSAL, "o1", listOf("i2"), "k1").exceptionOrNull()
        assertEquals(409, (fallo as? HttpException)?.code())
        assertEquals(emptyList<String>(), tablet.enLaCola())
    }

    // MARK: - Detrás de lo que ya está en la cola

    @Test fun `con una ronda de la cuenta en la cola la separación sale detrás de ella`() = runTest {
        coEvery { api.splitOrder(SUCURSAL, any(), any()) } returns SplitOrderResponse()
        tablet.encolar("ADD_ITEMS", """{"orderId":"o1","items":[]}""")
        assertEquals(Separada(Aplicado.AL_SINCRONIZAR), tablet.repo.splitOrder(SUCURSAL, "o1", listOf("i2"), "k1").getOrThrow())
        assertEquals(listOf("ADD_ITEMS PENDING", "SPLIT_ORDER PENDING"), tablet.enLaCola())
        coVerify(exactly = 0) { api.splitOrder(any(), any(), any()) }
    }

    @Test fun `un producto por sincronizar viaja con su llave y no como id del SERVIDOR`() = runTest {
        coEvery { api.splitOrder(SUCURSAL, any(), any()) } returns SplitOrderResponse()
        tablet.repo.splitOrder(SUCURSAL, "o1", listOf("i2", "sync:r1:0"), "k1").getOrThrow()
        assertEquals(json("""{"orderId":"o1","itemRefs":[{"id":"i2"},{"externalId":"sync:r1:0"}],"newLocalOrderId":"k1"}"""), tablet.payload("SPLIT_ORDER"))
        coVerify(exactly = 0) { api.splitOrder(any(), any(), any()) } // por HTTP sólo caben ids del SERVIDOR
    }

    @Test fun `una mesa abierta sin internet se separa con su id local`() = runTest {
        tablet.conRed.value = false
        tablet.abrir(TableSession.Active("m4", "4", "Salón", "local-1", "LOCAL", 1, 0, TableSession.Mode.ORDERING, isProvisional = true, localOrderId = "local-1"))
        tablet.encolar("OPEN_TABLE", """{"tableId":"m4","localOrderId":"local-1"}""")
        tablet.encolar("ADD_ITEMS", """{"localOrderId":"local-1","items":[]}""", id = "r1")
        tablet.repo.splitOrder(SUCURSAL, "local-1", listOf("sync:r1:1"), "k1").getOrThrow()
        assertEquals(json("""{"localOrderId":"local-1","itemRefs":[{"externalId":"sync:r1:1"}],"newLocalOrderId":"k1"}"""), tablet.payload("SPLIT_ORDER"))
    }

    // MARK: - Nada de una cuenta se adelanta a su separación

    private suspend fun todoEsperaDetras(): List<Any?> {
        elServidorAceptaTodo()
        val r = tablet.repo
        return listOf(
            r.addRound(SUCURSAL, "o1", emptyList(), 3).exceptionOrNull() is TableServiceRepository.PorLaCola,
            r.applyOrderDiscount(SUCURSAL, "o1", "d1").getOrNull(),
            r.applyManualOrderDiscount(SUCURSAL, "o1", DescuentoManualDeMesa("PERCENTAGE", 10.0, "", "llave-1"), null, encolarSinRed = true, provisional = false).getOrNull(),
            r.compWholeOrder(SUCURSAL, "o1", "Cumpleaños").getOrNull(),
            r.applyServiceCharge(SUCURSAL, "o1", "sc1").getOrNull(),
            r.moveOrder(SUCURSAL, "o1", "m5").getOrNull(),
            r.assignOrder(SUCURSAL, "o1", "mesero-2").getOrNull(),
            r.updateOrderDetails(SUCURSAL, "o1", OrderDetailsRequest(name = "Barra")).getOrNull()?.aplicado,
            r.splitOrderBySeat(SUCURSAL, "o1", listOf(1, 2)).isSuccess,
        )
    }
    private val todoQuedoEnLaCola = listOf(true, Aplicado.AL_SINCRONIZAR, DesenlaceDelManual.GUARDADO_SIN_RED, Aplicado.AL_SINCRONIZAR, Aplicado.AL_SINCRONIZAR,
        Aplicado.AL_SINCRONIZAR, Aplicado.AL_SINCRONIZAR, Aplicado.AL_SINCRONIZAR, true)
    private val susFilas = listOf("APPLY_DISCOUNT", "APPLY_DISCOUNT", "COMP_ORDER", "APPLY_SERVICE_CHARGE", "MOVE_ORDER", "ASSIGN_ORDER", "UPDATE_DETAILS",
        "SPLIT_BY_SEAT").map { "$it PENDING" }

    @Test fun `con la separación en la cola y con red lo demás de esa cuenta va detrás`() = runTest {
        tablet.encolar("SPLIT_ORDER", separacion)
        assertEquals(todoQuedoEnLaCola, todoEsperaDetras())
        assertEquals(listOf("SPLIT_ORDER PENDING") + susFilas, tablet.enLaCola())
        nadaSalioEnDirecto()
    }

    @Test fun `con un Deshacer en la cola también va detrás`() = runTest {
        tablet.encolar("MERGE_ORDERS", deshacer)
        assertEquals(todoQuedoEnLaCola, todoEsperaDetras())
        assertEquals(listOf("MERGE_ORDERS PENDING") + susFilas, tablet.enLaCola())
        nadaSalioEnDirecto()
    }

    @Test fun `sin poder leer la cola va detrás y nunca se da por limpia`() = runTest {
        elServidorAceptaTodo()
        tablet.disco.ilegible = true
        assertTrue(tablet.repo.addRound(SUCURSAL, "o1", emptyList(), 3).exceptionOrNull() is TableServiceRepository.PorLaCola)
        assertEquals(Aplicado.AL_SINCRONIZAR, tablet.repo.applyServiceCharge(SUCURSAL, "o1", "sc1").getOrNull())
        nadaSalioEnDirecto()
    }

    @Test fun `una separación de otra cuenta, una rechazada o una unión normal no detienen a nadie`() = runTest {
        elServidorAceptaTodo()
        tablet.encolar("SPLIT_ORDER", """{"orderId":"o9","itemRefs":[{"id":"x"}],"newLocalOrderId":"k9"}""")
        tablet.encolar("SPLIT_ORDER", separacion, id = "rechazada")
        tablet.disco.resolve("rechazada", STATUS_REJECTED, "BUSINESS_RULE", "No se pudo", null)
        tablet.encolar("MERGE_ORDERS", """{"orderId":"o1","sourceOrderId":"o7","porCuenta":true}""")
        assertEquals(4, tablet.repo.addRound(SUCURSAL, "o1", emptyList(), 3).getOrNull()?.version)
        assertEquals(Aplicado.AHORA, tablet.repo.applyOrderDiscount(SUCURSAL, "o1", "d1").getOrNull())
    }

    @Test fun `lo que sólo va en línea dice que espere y no llama`() = runTest {
        tablet.encolar("SPLIT_ORDER", separacion)
        val r = tablet.repo
        val respuestas = listOf(
            r.removeServiceCharge(SUCURSAL, "o1", "osc1"),
            r.removeOrderDiscount(SUCURSAL, "o1", "od1"),
            r.compItem(SUCURSAL, "o1", "i1", "Cumpleaños"),
            r.voidItem(SUCURSAL, "o1", "i1", "Error"),
            r.redeemLoyaltyPoints(SUCURSAL, "o1", "c1", 100, 10.0),
            r.applyOrderCoupon(SUCURSAL, "o1", "HOLA"),
            // Los que piden el PIN del gerente nunca van a la cola: tampoco se adelantan.
            r.applyOrderDiscount(SUCURSAL, "o1", "d1", pideAprobacion = true),
            r.applyManualOrderDiscount(SUCURSAL, "o1", DescuentoManualDeMesa("PERCENTAGE", 10.0, "", "llave-1"), null, encolarSinRed = false, provisional = false),
        )
        assertEquals(List(8) { espera }, respuestas.map { it.exceptionOrNull()?.message })
        assertEquals(listOf("SPLIT_ORDER PENDING"), tablet.enLaCola())
    }

    // MARK: - Lo que lee el MESERO

    @Test fun `la ronda que espera a la separación lo dice y no culpa al internet`() = runTest {
        elServidorAceptaTodo()
        tablet.cuentas["o1"] = mesa4()
        tablet.abrirMesa4()
        val pantalla = tablet.pantalla()
        try {
            pantalla.loadCheck()
            esperarHasta("leer la cuenta") { pantalla.check.value?.items?.size == 3 }
            tablet.encolar("SPLIT_ORDER", separacion)
            var texto: String? = null
            pantalla.addCustomAmount("Café", 3500)
            pantalla.sendRound { _, t -> texto = t }
            esperarHasta("mandar la ronda") { texto != null }
            assertEquals("Ronda guardada: sale en cuanto suba la separación.", texto)
            assertEquals(listOf("SPLIT_ORDER PENDING", "ADD_ITEMS PENDING"), tablet.enLaCola())
            assertEquals(1, pantalla.queued.value.size)
            nadaSalioEnDirecto()
        } finally { pantalla.viewModelScope.cancel() }
    }

    @Test fun `ese aviso no detiene a la pistola de códigos`() {
        assertTrue(TableOrderViewModel.dejaSeguirLaPistola("Ronda guardada: sale en cuanto suba la separación."))
        assertFalse(TableOrderViewModel.dejaSeguirLaPistola("No se pudo enviar la ronda"))
    }

    @Test fun `el aviso de separar sale de lo que pasó y no de la conexión de antes del toque`() = runTest {
        tablet.cuentas["o1"] = mesa4()
        tablet.abrirMesa4()
        val pantalla = tablet.pantalla()
        try {
            pantalla.loadCheck()
            esperarHasta("leer la cuenta") { pantalla.check.value?.items?.size == 3 }
            // Con WiFi, pero el SERVIDOR no contesta: quedó en la cola.
            coEvery { api.splitOrder(SUCURSAL, "o1", any()) } throws SocketTimeoutException()
            pantalla.splitItems(listOf("i2", "i3")) {}
            esperarHasta("separar") { pantalla.actionMessage.value != null }
            assertEquals("Cuenta separada — 2 productos; se sincroniza al volver la señal", pantalla.actionMessage.value)
            assertNull(tablet.payload("SPLIT_ORDER")["localOrderId"])
        } finally { pantalla.viewModelScope.cancel() }
    }
}
