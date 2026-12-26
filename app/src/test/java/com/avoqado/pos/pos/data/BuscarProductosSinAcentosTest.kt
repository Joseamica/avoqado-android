package com.avoqado.pos.pos.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:f240839f:D7: el buscador de «Cambio» tampoco cuenta los acentos. Sin red: el catálogo sale del disco del aparato. */
class BuscarProductosSinAcentosTest {
    private val almacen = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" }
    private val disco = mockk<PayloadCache>(relaxed = true) {
        coEvery { load(PayloadCache.TYPE_PRODUCTS, "venue-1") } returns PayloadCache.Cached(
            """[{"id":"cafe","name":"Café Americano","sku":"CAF-01"},{"id":"agua","name":"Agua de Piña","description":"Fría, con azúcar"}]""", 0L,
        )
    }
    private val sinRed = mockk<OkHttpClient> { every { newCall(any()) } answers { throw java.io.IOException("sin red") } }

    @Test
    fun `sin acentos, en mayusculas, por descripcion y por codigo`() = runTest {
        val repo = ProductsRepository(almacen, sinRed, disco)
        repo.fetchProducts()
        fun buscar(q: String) = repo.searchProducts(q).map { it.id }
        for (q in listOf("cafe", "CAFE", "café", "CAFÉ", "af-0")) assertEquals(q, listOf("cafe"), buscar(q))
        for (q in listOf("pina", "piña", "azucar")) assertEquals(q, listOf("agua"), buscar(q))
        assertEquals("sin texto sale todo, como hoy", listOf("cafe", "agua"), buscar(" "))
    }
}
