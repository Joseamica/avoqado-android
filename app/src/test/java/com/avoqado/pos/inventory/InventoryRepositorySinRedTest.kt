package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.InventoryRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:fadcb147:D27/D28 — con la carga fallida por falta de red, Conteos decía «No hay conteos de inventario · Crea tu primer
 * conteo…» y Existencias «Sin artículos con inventario». El repositorio dice ahora si la última carga falló SIN RED, para
 * que la pantalla lo diga en gris; la siguiente respuesta del servidor lo apaga.
 */
class InventoryRepositorySinRedTest {
    private val server = MockWebServer()
    private val client = OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
    private val repo = InventoryRepository(
        mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" },
        client,
        mockk(relaxed = true),
        mockk(relaxed = true),
    )

    @After
    fun tearDown() {
        System.clearProperty("avoqado.test.baseUrl")
        server.shutdown()
    }

    @Test
    fun `P2 D27 D28 sin red las dos listas quedan marcadas y la respuesta del servidor las desmarca`() = runBlocking {
        // Nadie escucha en ese puerto: conexión rechazada, como con el WiFi sin internet.
        val apagado = MockWebServer().apply { start() }
        System.setProperty("avoqado.test.baseUrl", apagado.url("/api/v1").toString().trimEnd('/'))
        apagado.shutdown()

        assertTrue(repo.fetchStockOverview().isFailure)
        assertTrue(repo.fetchStockCounts().isFailure)
        assertTrue(repo.existenciasSinRed.value)
        assertTrue(repo.conteosSinRed.value)

        server.start()
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString().trimEnd('/'))
        server.enqueue(MockResponse().setBody("""{"success":true,"items":[],"pagination":{"page":1,"pageSize":100,"total":0,"totalPages":0}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"counts":[]}"""))

        assertTrue(repo.fetchStockOverview().isSuccess)
        assertTrue(repo.fetchStockCounts().isSuccess)
        assertFalse("una lista vacía DE VERDAD sí dice «No hay…»", repo.existenciasSinRed.value)
        assertFalse(repo.conteosSinRed.value)
    }

    @Test
    fun `P2 D27 D28 un error del servidor no es falta de red`() = runBlocking {
        server.start()
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString().trimEnd('/'))
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(500))

        assertTrue(repo.fetchStockOverview().isFailure)
        assertTrue(repo.fetchStockCounts().isFailure)
        assertFalse(repo.existenciasSinRed.value)
        assertFalse(repo.conteosSinRed.value)
    }
}
