package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.data.lan.Apertura
import com.avoqado.pos.core.data.lan.LanHubService
import com.avoqado.pos.core.data.lan.LeaseOutcome
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncIntentsRequest
import com.avoqado.pos.core.data.sync.SyncIntentsResponse
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.tables.data.Aplicado
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OrderDetailsRequest
import com.avoqado.pos.tables.data.OrderDetailsResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:0dc01bdd:D3 (Codex r1 #1): el tipo de una cuenta que sigue por subir va detrás de su apertura, con la cola, el repositorio y el disco de verdad. */
@OptIn(ExperimentalCoroutinesApi::class)
class AbrirCuentaConTipoTest : ConTabletaDePrueba() {
    private val sinHub = mockk<LanHubService>(relaxed = true) {
        every { abrirApertura(any(), any(), any()) } answers { Apertura("ap", firstArg(), secondArg(), thirdArg(), SUCURSAL, 0L) }
        coEvery { esperarApertura(any(), any(), any()) } returns LeaseOutcome.NoHub
    }

    /** «+ Abrir cuenta» → Ana → Recoger → Abrir. */
    private suspend fun TestScope.abrirAna() {
        tablet.plano = listOf(DiningTable(id = "f1", number = "Barra 1", capacity = 1, isTabSlot = true))
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        var entro = false
        tablet.planoDeMesas(sinHub).run { empezarAbrirCuenta(); abrirCuenta("Ana", 0, "PICKUP") { entro = true } }
        esperarHasta("abrir la cuenta de Ana") { entro }
    }

    @Test fun `con internet y la apertura todavia en camino, la primera comanda de Ana dice Recoger y todo sube en orden`() = runTest {
        // El SERVIDOR no contesta la apertura: el internet está lento.
        val contesta = CompletableDeferred<Unit>()
        coEvery { tablet.api.syncIntents(SUCURSAL, any(), any()) } coAnswers {
            contesta.await(); SyncIntentsResponse(data = secondArg<SyncIntentsRequest>().intents.map { SyncAck(it.id, "RETRY") })
        }
        tablet.cola.start(SUCURSAL)
        abrirAna()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("leer el tipo de Ana") { pantalla.tipoDeLaCuenta() != null }
        assertEquals("PICKUP", pantalla.tipoDeLaCuenta())

        pantalla.addProductWithModifiers(Product(id = "p-flan", name = "Flan", priceValue = 70.0), 1, emptyList(), null)
        var mandada = false
        pantalla.sendRound { _, _ -> mandada = true }
        esperarHasta("mandar la ronda") { mandada && !pantalla.isLoadingCheck.value }

        assertEquals(listOf("OPEN_TABLE", "UPDATE_DETAILS", "ADD_ITEMS"), tablet.disco.filas.map { it.type })
        assertEquals("las tres de la misma cuenta", 1, tablet.disco.filas.map { json(it.payloadJson)["localOrderId"]?.jsonPrimitive?.content }.toSet().size)
        val pedidos = mutableListOf<List<ComandaDispatcher.Pedido>>()
        verify { tablet.cocina.despacharEnFondo(any(), any(), capture(pedidos), any(), any(), any(), any(), any()) }
        assertEquals(listOf("Ana · Recoger"), pedidos.flatten().map { it.orderType })
        coVerify(exactly = 0) { tablet.api.updateOrderDetails(any(), any(), any()) }
    }

    /** Le pasa también a una mesa abierta sin red cuando vuelve el internet: el SERVIDOR no la conoce por su id local. */
    @Test fun `con la apertura en la cola, cambiar el tipo va detras de ella aunque ya haya internet`() = runTest {
        coEvery { tablet.api.updateOrderDetails(SUCURSAL, any(), any()) } returns OrderDetailsResponse()
        abrirSinRed()
        tablet.conRed.value = true

        assertEquals(Aplicado.AL_SINCRONIZAR, tablet.repo.updateOrderDetails(SUCURSAL, "local-1", OrderDetailsRequest(orderType = "TAKEOUT")).getOrThrow().aplicado)

        assertEquals(listOf("OPEN_TABLE PENDING", "UPDATE_DETAILS PENDING"), tablet.enLaCola())
        assertEquals(json("""{"localOrderId":"local-1","orderType":"TAKEOUT"}"""), tablet.payload("UPDATE_DETAILS"))
        coVerify(exactly = 0) { tablet.api.updateOrderDetails(any(), any(), any()) }
    }

    /** El de antes llegaría al SERVIDOR después y le ganaría al que el MESERO acaba de elegir. */
    @Test fun `con un tipo esperando en la cola, el siguiente va detras y no se le adelanta`() = runTest {
        coEvery { tablet.api.updateOrderDetails(SUCURSAL, any(), any()) } returns OrderDetailsResponse()
        abrirMesa4()
        tablet.encolar("UPDATE_DETAILS", """{"orderId":"o1","orderType":"PICKUP"}""")

        val guardado = tablet.repo.updateOrderDetails(SUCURSAL, "o1", OrderDetailsRequest(orderType = "TAKEOUT")).getOrThrow()

        assertEquals(Aplicado.AL_SINCRONIZAR, guardado.aplicado)
        assertEquals(listOf("PICKUP", "TAKEOUT"), tablet.disco.filas.map { json(it.payloadJson).getValue("orderType").jsonPrimitive.content })
        coVerify(exactly = 0) { tablet.api.updateOrderDetails(any(), any(), any()) }
    }

    /** Directo, y se queda en la cola ya confirmado: de ahí lo lee la comanda. */
    @Test fun `sin nada en la cola el tipo sale directo, como siempre`() = runTest {
        coEvery { tablet.api.updateOrderDetails(SUCURSAL, any(), any()) } returns OrderDetailsResponse()
        abrirMesa4()
        assertEquals(Aplicado.AHORA, tablet.repo.updateOrderDetails(SUCURSAL, "o1", OrderDetailsRequest(orderType = "TAKEOUT")).getOrThrow().aplicado)
        assertEquals(listOf("UPDATE_DETAILS ACKED"), tablet.enLaCola())
    }
}
