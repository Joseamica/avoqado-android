package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.FalloDeLectura
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * hz:133bb4b6:D2: una sucursal que el aparato nunca bajó, con el SERVIDOR sin contestar, NO es «No hay mesas configuradas».
 * La pantalla distingue «la carga falló y no hay nada guardado» (fallo) de «el servidor contestó una lista vacía» (null).
 */
class MesasSinCargarTest {

    private val api = mockk<ApiService>()
    private val cache = mockk<PayloadCache>(relaxed = true).also { coEvery { it.load(any(), any()) } returns null }
    private fun repo() = TableServiceRepository(api, cache, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), coloresDeMesaEnMemoria())

    @Test
    fun `servidor colgado y nada guardado no es lista vacia`() = runTest {
        coEvery { api.getTables("B") } throws SocketTimeoutException("timeout")
        val r = repo()
        r.refresh("B")
        assertEquals(emptyList<DiningTable>(), r.tables.value)
        assertEquals(FalloDeLectura.SIN_RED, r.falloSinMesas.value)
    }

    @Test
    fun `el servidor contesta una lista vacia`() = runTest {
        coEvery { api.getTables("B") } returns TablesResponse(data = emptyList())
        val r = repo()
        r.refresh("B")
        assertNull(r.falloSinMesas.value)
    }

    @Test
    fun `al reintentar con red el aviso se va`() = runTest {
        coEvery { api.getTables("B") } throws IOException("sin red")
        val r = repo()
        r.refresh("B")
        coEvery { api.getTables("B") } returns TablesResponse(data = listOf(DiningTable(id = "t1", number = "1")))
        r.refresh("B")
        assertNull(r.falloSinMesas.value)
        assertEquals(1, r.tables.value.size)
    }

    @Test
    fun `sin red pero con mesas guardadas no avisa`() = runTest {
        coEvery { api.getTables("B") } returns TablesResponse(data = listOf(DiningTable(id = "t1", number = "1")))
        val guardado = slot<String>()
        coEvery { cache.save(PayloadCache.TYPE_TABLES, "B", capture(guardado)) } returns Unit
        repo().refresh("B")

        coEvery { api.getTables("B") } throws IOException("sin red")
        coEvery { cache.load(PayloadCache.TYPE_TABLES, "B") } returns PayloadCache.Cached(guardado.captured, System.currentTimeMillis())
        val sinRed = repo()
        sinRed.refresh("B")
        assertEquals(1, sinRed.tables.value.size)
        assertNull(sinRed.falloSinMesas.value)
    }

    @Test
    fun `el fallo de otra sucursal no se queda al cambiar`() = runTest {
        coEvery { api.getTables("B") } throws IOException("sin red")
        coEvery { api.getTables("A") } returns TablesResponse(data = emptyList())
        val r = repo()
        r.refresh("B")
        r.refresh("A")
        assertNull(r.falloSinMesas.value)
    }

    /** hz:7f6c365e:D3: la relectura que nadie pidió lleva la marca de fondo (su 403 no abre el PIN); la de la pantalla de Mesas, no. */
    @Test
    fun `P2 solo la relectura de fondo del plano lleva la marca`() = runTest {
        coEvery { api.getTables("B", any()) } returns TablesResponse(data = emptyList())
        val r = repo()
        r.refresh("B")
        coVerify(exactly = 1) { api.getTables("B", null) }
        kotlinx.coroutines.withContext(com.avoqado.pos.core.data.network.CargaDeFondo.enElContexto) { r.refresh("B") }
        coVerify(exactly = 1) { api.getTables("B", "1") }
    }
}
