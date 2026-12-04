package com.avoqado.pos.inventory

import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.pos.data.ProductsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * hz:7dc9092c:D8 (Codex r1 #3): con todas las páginas, la lista de Inventario tarda varias respuestas. Tras recibir
 * mercancía, el catálogo de «Cobrar» (donde un producto sale «Agotado») no debe esperar a que termine esa lista.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StockRefresherEnParaleloTest {

    @Test
    fun `P2 el catalogo de Cobrar no espera a que terminen las paginas del inventario`() = runTest {
        val inventario = mockk<InventoryRepository>()
        val productos = mockk<ProductsRepository>(relaxed = true)
        val inventarioTermina = CompletableDeferred<Unit>()
        coEvery { inventario.fetchStockOverview() } coAnswers { inventarioTermina.await(); Result.success(Unit) }
        coEvery { inventario.fetchRawMaterials() } returns Result.success(Unit)

        val refresco = launch { StockRefresher(inventario, productos).refreshAfterStockChange() }
        runCurrent()

        // La lista de Inventario sigue bajando páginas y «Cobrar» ya pidió su catálogo.
        coVerify(exactly = 1) { productos.fetchProducts() }
        coVerify(exactly = 1) { inventario.fetchRawMaterials() }

        inventarioTermina.complete(Unit)
        refresco.join()
    }
}
