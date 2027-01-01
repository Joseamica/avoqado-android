package com.avoqado.pos.core.domain.printing

import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.printing.data.ComandasCanceladasResponse
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailResponse
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:0555ee15:D28: qué se cancela en papel, dónde y cuántas veces. Lo que insiste y se guarda lo prueba [ComandaDispatcherTest]. */
class CancelacionEnPapelTest {
    private val api = mockk<ApiService>()
    private val config = mockk<PrintConfigRepository>(relaxed = true)
    private val impresoras = mockk<PrinterService>(relaxed = true)
    private val catalogo = mockk<ProductsRepository> { every { getProduct(any()) } returns null }
    private val pendientes = mockk<ComandasPendientesStore>(relaxed = true)
    private val despachador = mockk<ComandaDispatcher>()
    private val salieron = mutableListOf<ComandaDispatcher.Pedido>()

    private val conPapel = StationInfo(id = "cocina", name = "Cocina", printerId = "p1", active = true)
    private val soloPantalla = StationInfo(id = "barra", name = "Barra", printerId = null, active = true, hasKitchenDisplay = true)
    private fun platillo(id: String, producto: String? = "taco", enviado: String? = "2026-12-31T18:00:00Z") = OrderDetailItem(id = id, productId = producto,
        productName = "Taco", quantity = 2, categoryId = "comida", sentToKitchenAt = enviado, externalId = "sync:r:$id")
    private fun cuenta(vararg items: OrderDetailItem) = OrderDetail(id = "o", orderNumber = "A1", items = items.toList())

    private fun TestScope.papel(estacion: StationInfo? = conPapel, cocina: Boolean = true): CancelacionEnPapel {
        coEvery { config.savedConfig("v") } returns PrintConfig(stations = listOfNotNull(estacion), defaultStationId = estacion?.id)
        every { impresoras.savedPrinters } returns MutableStateFlow(if (!cocina) emptyList() else
            listOf(SavedPrinter(id = "k", name = "Cocina", connectionType = "wifi", address = "192.168.1.50", port = 9100, roles = listOf("kitchen"))))
        every { pendientes.renglonesPorSalir("v") } returns emptySet()
        coEvery { pendientes.esperarLoQueSale("v", any(), any()) } coAnswers { thirdArg<suspend (Set<String>) -> Unit>()(secondArg()) }
        every { despachador.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            salieron += thirdArg<List<ComandaDispatcher.Pedido>>()
            Job()
        }
        return CancelacionEnPapel(api, config, impresoras, catalogo, pendientes, despachador).also { it.fondo = this }
    }
    private fun nombres() = salieron.flatMap { it.lines }.map { it.productName }

    @Test fun `el producto cancelado sale una sola vez, con su mesa y su nombre`() = runTest {
        val papel = papel()
        val item = platillo("i1")
        papel.producto("v", cuenta(item), item, "Mesa 5")
        papel.producto("v", cuenta(item), item, "Mesa 5")
        advanceUntilIdle()
        assertEquals(listOf("Mesa 5 · CANCELADO"), salieron.map { it.orderType })
        assertEquals(listOf("CANCELADO"), salieron.single().encabezado!!.map { it.trim('\u0001') }) // en negritas desde el primer intento
        assertEquals(listOf("CANCELADO · Taco"), nombres())
        assertEquals("cancelado:i1", salieron.single().lines.single().orderItemId)
    }

    @Test fun `la cuenta cancelada saca lo que si se mando a cocina y no lo que sigue por salir`() = runTest {
        val papel = papel()
        coEvery { api.getOrderDetailEnSegundoPlano("v", "o") } throws IOException("sin red") andThen
            OrderDetailResponse(order = cuenta(platillo("i1"), platillo("i2", enviado = null), platillo("i3", producto = null), platillo("i4")))
        every { pendientes.renglonesPorSalir("v") } returns setOf("sync:r:i4")
        papel.cuenta("v", "o", "Mesa 5") {}
        advanceUntilIdle()
        assertEquals(listOf("cancelado:i1"), salieron.single().lines.map { it.orderItemId })
    }

    @Test fun `primero espera a la comanda que esta saliendo y luego decide`() = runTest {
        val papel = papel()
        val item = platillo("i1")
        // Mientras salía no se sabe; al terminar resulta que no salió: la comanda irá sin lo cancelado y la hoja sobra.
        coEvery { pendientes.esperarLoQueSale("v", setOf("sync:r:i1"), any()) } coAnswers {
            every { pendientes.renglonesPorSalir("v") } returns setOf("sync:r:i1")
            thirdArg<suspend (Set<String>) -> Unit>()(secondArg())
        }
        papel.producto("v", cuenta(item), item, "Mesa 5")
        advanceUntilIdle()
        assertEquals(emptyList<String>(), nombres())
    }

    @Test fun `solo pantalla o sin cocina - no sale hoja`() = runTest {
        val item = platillo("i1")
        papel(soloPantalla).producto("v", cuenta(item), item, "Mesa 5")
        advanceUntilIdle()
        papel(estacion = null, cocina = false).producto("v", cuenta(item), item, "Mesa 5")
        advanceUntilIdle()
        assertEquals(emptyList<String>(), nombres())
    }

    @Test fun `respuesta perdida - sale solo si el SERVIDOR dice que se cancelo`() = runTest {
        val papel = papel()
        val item = platillo("i1")
        coEvery { api.comandasCanceladas("v", any()) } returns ComandasCanceladasResponse(true, ComandasCanceladasResponse.Datos(emptyList()))
        papel.productoEnDuda("v", cuenta(item), item, "Mesa 5")
        advanceUntilIdle()
        assertEquals(emptyList<String>(), nombres())

        coEvery { api.comandasCanceladas("v", any()) } throws IOException("sin red") andThen
            ComandasCanceladasResponse(true, ComandasCanceladasResponse.Datos(listOf("sync:r:i1")))
        papel.productoEnDuda("v", cuenta(item), item, "Mesa 5")
        advanceUntilIdle()
        assertEquals(listOf("CANCELADO · Taco"), nombres())
    }

    @Test fun `cuenta en duda - sale solo cuando ya consta cancelada, y sin aviso si no`() = runTest {
        val papel = papel()
        coEvery { api.getOrderDetailEnSegundoPlano("v", "o") } returns OrderDetailResponse(order = cuenta(platillo("i1")).copy(status = "CONFIRMED"))
        papel.cuenta("v", "o", "Mesa 5", enDuda = true)
        advanceUntilIdle()
        assertEquals(emptyList<String>(), nombres())
        coEvery { api.getOrderDetailEnSegundoPlano("v", "o") } returns OrderDetailResponse(order = cuenta(platillo("i1")).copy(status = "CANCELLED"))
        papel.cuenta("v", "o", "Mesa 5", enDuda = true)
        advanceUntilIdle()
        assertEquals(listOf("CANCELADO · Taco"), nombres())
    }

    @Test fun `si la cuenta no se pudo leer, se dice`() = runTest {
        val papel = papel()
        coEvery { api.getOrderDetailEnSegundoPlano("v", "o") } throws IOException("sin red")
        var avisos = 0
        papel.cuenta("v", "o", "Mesa 5") { avisos++ }
        advanceUntilIdle()
        assertEquals(1, avisos)
    }
}
