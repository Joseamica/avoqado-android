package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.RechazoYaAvisado
import com.avoqado.pos.inventory.data.TRANSFERENCIA_SIN_CONEXION
import com.avoqado.pos.inventory.data.TRANSFERENCIA_SIN_CONFIRMAR
import com.avoqado.pos.inventory.data.local.InventoryTransferDao
import com.avoqado.pos.inventory.data.local.InventoryTransferEntity
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:8a5afd58:D5 — al fallar una transferencia salía «No se pudo completar · Failed to connect to /…». Se dice en español qué
 * pasó: no salió (sin conexión), no se sabe (salió y no hubo respuesta) o el motivo del servidor.
 */
class InventoryRepositoryTransferenciasTest {
    private val server = MockWebServer()
    private val client = OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS).readTimeout(1, TimeUnit.SECONDS).build()
    private val repo = repositorio(client)

    private fun repositorio(http: OkHttpClient) = InventoryRepository(
        mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" },
        http,
        mockk(relaxed = true),
        // Como Room: el Flow no termina nunca.
        mockk<InventoryTransferDao>(relaxed = true) { every { getByVenue(any()) } returns MutableStateFlow(emptyList()) },
    )

    @After
    fun tearDown() {
        System.clearProperty("avoqado.test.baseUrl")
        server.shutdown()
    }

    private fun apuntarA(url: String) = System.setProperty("avoqado.test.baseUrl", url.trimEnd('/'))

    private suspend fun crear() = repo.createTransfer("Almacén", "Barra", emptyList()).exceptionOrNull()?.message

    private suspend fun enviar() = repo.updateTransferStatus("tr-1", "IN_TRANSIT", "DRAFT").exceptionOrNull()?.message

    @Test
    fun `P2 D5 sin red se dice que se necesita internet y la recarga de la lista termina`() = runBlocking {
        // Nadie escucha en ese puerto: conexión rechazada.
        val apagado = MockWebServer().apply { start() }
        apuntarA(apagado.url("/api/v1").toString())
        apagado.shutdown()

        assertEquals(TRANSFERENCIA_SIN_CONEXION, crear())
        assertEquals(TRANSFERENCIA_SIN_CONEXION, enviar())
        // Antes se quedaba esperando para siempre la copia guardada del aparato.
        assertTrue(withTimeout(5_000) { repo.fetchTransfers() }.isFailure)
    }

    @Test
    fun `P2 D5 si la peticion salio y no hubo respuesta no se afirma nada`() = runBlocking {
        server.start()
        apuntarA(server.url("/api/v1").toString())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setResponseCode(502))

        assertEquals(TRANSFERENCIA_SIN_CONFIRMAR, crear())
        assertEquals(TRANSFERENCIA_SIN_CONFIRMAR, enviar())
    }

    @Test
    fun `P2 D5 el rechazo del servidor se muestra con su motivo`() = runBlocking {
        server.start()
        apuntarA(server.url("/api/v1").toString())
        val motivo = "La transferencia ya está «Cancelado»: no se puede pasar a «En tránsito»."
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"message":"$motivo"}"""))

        assertEquals(motivo, enviar())
    }

    @Test
    fun `P2 D5 un 2xx que no trae el estado pedido no se canta como hecho`() = runBlocking {
        server.start()
        apuntarA(server.url("/api/v1").toString())
        server.enqueue(MockResponse().setBody("<html>Bienvenido al WiFi</html>"))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"id":"otra","status":"IN_TRANSIT"}}"""))

        repeat(3) { assertEquals(TRANSFERENCIA_SIN_CONFIRMAR, enviar()) }

        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"id":"tr-1","status":"IN_TRANSIT"}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[]}"""))
        assertTrue(repo.updateTransferStatus("tr-1", "IN_TRANSIT", "DRAFT").isSuccess)
    }

    @Test
    fun `D2 la tablet manda el estado que vio para que el servidor no guarde sobre uno que ya cambio`() = runBlocking {
        server.start()
        apuntarA(server.url("/api/v1").toString())
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"id":"tr-1","status":"CANCELLED"}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[]}"""))

        repo.updateTransferStatus("tr-1", "CANCELLED", "DRAFT")

        val cuerpo = server.takeRequest().body.readUtf8()
        assertTrue(cuerpo, cuerpo.contains("\"status\":\"CANCELLED\"") && cuerpo.contains("\"fromStatus\":\"DRAFT\""))
    }

    @Test
    fun `P2 D5 si la sesion no se pudo renovar tras salir tampoco se dice sin conexion`() = runBlocking {
        server.start()
        apuntarA(server.url("/api/v1").toString())
        server.enqueue(MockResponse().setResponseCode(401))
        val repoSinSesion = repositorio(client.newBuilder().authenticator { _, _ -> throw SesionSinRenovar("sin red") }.build())

        val dicho = repoSinSesion.updateTransferStatus("tr-1", "IN_TRANSIT", "DRAFT").exceptionOrNull()?.message

        assertEquals(TRANSFERENCIA_SIN_CONFIRMAR, dicho)
    }

    @Test
    fun `P2 D5 si la peticion ya salio una vez no se dice sin conexion`() = runBlocking {
        server.start()
        apuntarA(server.url("/api/v1").toString())
        // OkHttp reenvía solo este 503 y el reenvío ya no encuentra a nadie.
        server.enqueue(
            MockResponse().setResponseCode(503).addHeader("Retry-After", "0")
                .setSocketPolicy(SocketPolicy.SHUTDOWN_SERVER_AFTER_RESPONSE),
        )

        assertEquals(TRANSFERENCIA_SIN_CONFIRMAR, crear())
    }

    @Test
    fun `P2 D5 un 408 tampoco confirma que no se guardo`() = runBlocking {
        server.start()
        apuntarA(server.url("/api/v1").toString())
        repeat(2) { server.enqueue(MockResponse().setResponseCode(408)) }

        assertEquals(TRANSFERENCIA_SIN_CONFIRMAR, enviar())
    }

    @Test
    fun `P2 D5 la falta de permiso ya la avisa la app y la de un intermediario no`() = runBlocking {
        server.start()
        apuntarA(server.url("/api/v1").toString())
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"Sin permiso","required":"inventory:create"}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("<html>bloqueado</html>"))

        assertTrue(repo.updateTransferStatus("tr-1", "IN_TRANSIT", "DRAFT").exceptionOrNull() is RechazoYaAvisado)
        assertFalse(repo.updateTransferStatus("tr-1", "IN_TRANSIT", "DRAFT").exceptionOrNull() is RechazoYaAvisado)
    }

    private fun listaCon(estado: String) = MockResponse().setBody(
        """{"success":true,"transfers":[{"id":"tr-1","venueId":"venue-1","fromLocationName":"Almacén","toLocationName":"Barra",""" +
            """"status":"$estado","createdAt":"2026-12-09T00:00:00Z","createdByName":"Ana"}]}""",
    )

    @Test
    fun `P2 D5 una lectura de la lista que se atrasa no pisa a la que salio despues`() = runBlocking {
        server.start()
        apuntarA(server.url("/api/v1").toString())
        server.enqueue(listaCon("DRAFT").setBodyDelay(500, TimeUnit.MILLISECONDS))
        server.enqueue(listaCon("CANCELLED"))

        val vieja = async(Dispatchers.IO) { repo.fetchTransfers() }
        server.takeRequest()
        repo.fetchTransfers()
        vieja.await()

        assertEquals("CANCELLED", repo.transfers.value.single().status)
    }

    @Test
    fun `P2 D5 un error del servidor al listar deja la copia guardada, no una lista vacia`() = runBlocking {
        server.start()
        apuntarA(server.url("/api/v1").toString())
        val guardada = InventoryTransferEntity(
            id = "tr-9", venueId = "venue-1", fromLocationName = "Almacén", toLocationName = "Barra", status = "DRAFT",
            createdAt = "2026-12-09T00:00:00Z", createdByName = "Ana",
        )
        val conCopia = InventoryRepository(
            mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" },
            client,
            mockk(relaxed = true),
            mockk<InventoryTransferDao>(relaxed = true) { every { getByVenue(any()) } returns MutableStateFlow(listOf(guardada)) },
        )
        server.enqueue(MockResponse().setResponseCode(500))

        assertTrue(conCopia.fetchTransfers().isFailure)
        assertEquals("tr-9", conCopia.transfers.value.single().id)
    }
}
