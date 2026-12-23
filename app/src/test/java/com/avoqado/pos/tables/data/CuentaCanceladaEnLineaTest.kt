package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncOutbox
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.net.ConnectException
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:74e85c6b:D2 (Codex plan r2 H2 y H8): cancelar o separar una cuenta EN LÍNEA no pasa por la cola. Si no queda anotado, la caja le
 * mandaría a una pantalla que se prende tarde la comanda de una cuenta que aquí mismo se canceló.
 */
class CuentaCanceladaEnLineaTest {
    private val api = mockk<ApiService>()
    private val cola = mockk<SyncOutbox>(relaxed = true)
    private val carpeta = Files.createTempDirectory("cancelada").toFile()
    private val sesion = TableSession()
    private val guardado = mockk<CachedPayloadDao>(relaxed = true).also { dao -> coEvery { dao.get(any()) } returns null }
    private val repo = TableServiceRepository(api, PayloadCache(guardado), cola, sesion, mockk(relaxed = true),
        TableRoundDraftStore(carpeta), coloresDeMesaEnMemoria())
    private val uno = listOf(OrderDetailItem("i1"))
    @After fun limpiar() { carpeta.deleteRecursively() }

    @Test fun `lo que el SERVIDOR confirma en linea queda anotado`() = runTest {
        coEvery { api.cancelOrder("v", "mesa", any()) } returns SimpleSuccessResponse()
        coEvery { api.cancelOrderEsperando("v", "cobro", any(), any(), any()) } returns CancelacionDeCuenta(success = true)
        coEvery { api.splitOrder("v", "por-producto", any()) } returns SplitOrderResponse()
        coEvery { api.splitOrderBySeat("v", "por-puesto") } returns SimpleSuccessResponse()

        repo.cancelOrder("v", "mesa", "Error").getOrThrow()
        repo.cancelarEnLinea("v", "cobro", "Error").getOrThrow()
        repo.splitOrder("v", "por-producto", uno, "k1").getOrThrow()
        repo.splitOrderBySeat("v", "por-puesto", listOf(1, 2)).getOrThrow()

        coVerify(exactly = 1) { cola.anotarHechoEnLinea("v", "CANCEL_ORDER", "mesa") }
        coVerify(exactly = 1) { cola.anotarHechoEnLinea("v", "CANCEL_ORDER", "cobro") }
        coVerify(exactly = 1) { cola.anotarHechoEnLinea("v", "SPLIT_ORDER", "por-producto") }
        coVerify(exactly = 1) { cola.anotarHechoEnLinea("v", "SPLIT_BY_SEAT", "por-puesto") }
    }

    @Test fun `lo que se fue a la cola o fallo no se anota`() = runTest {
        coEvery { api.cancelOrder(any(), any(), any()) } throws ConnectException("sin red")
        coEvery { api.splitOrder(any(), any(), any()) } throws ConnectException("sin red")
        coEvery { api.splitOrderBySeat(any(), any()) } throws IllegalStateException("el SERVIDOR dijo que no")
        coEvery { api.cancelOrderEsperando(any(), any(), any(), any(), any()) } returns CancelacionDeCuenta(success = false)

        assertTrue(repo.cancelOrder("v", "o", "Error").isSuccess)
        // Separar por la cola guarda la cuenta nueva en su mesa: hacen falta el plano y la cuenta abierta (hz:14c40593:D4).
        coEvery { api.getTables("v") } returns TablesResponse(data = listOf(DiningTable("m", "1", openOrders = listOf(OpenCheckSummary("o")))))
        repo.refresh("v").getOrThrow()
        sesion.start(TableSession.Active("m", "1", null, "o", "1", 1, 0, TableSession.Mode.ORDERING))
        assertTrue(repo.splitOrder("v", "o", uno, "k1").isSuccess)
        assertTrue(repo.splitOrder("v", "o", listOf(OrderDetailItem("sync:r1:0")), "k2").isSuccess)
        assertTrue(repo.splitOrderBySeat("v", "o", listOf(1)).isFailure)
        assertTrue(repo.cancelarEnLinea("v", "o", "Error").isFailure)

        coVerify(exactly = 0) { cola.anotarHechoEnLinea(any(), any(), any()) }
    }
}
