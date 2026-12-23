package com.avoqado.pos.reservations.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ConnectivityInterceptor
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.model.AddToWaitlistRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

class WaitlistApiTest {
    @get:Rule val server = MockWebServer()

    private val bandera = mockk<ConnectivityMonitor>(relaxed = true)
    private var plazos = 0 to 0
    private val client = OkHttpClient.Builder()
        .addInterceptor(ConnectivityInterceptor(bandera))
        .addInterceptor { plazos = it.connectTimeoutMillis() to it.readTimeoutMillis(); it.proceed(it.request()) }
        .build()
    private val api = WaitlistApi(mockk<SecureStorage> { every { venueId } returns "v1" }, client) { server.url("/api/v1").toString() }

    /** El SERVIDOR recibe la petición y la conexión se corta antes de la respuesta. */
    private val corte = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    private val anotada = """{"id":"w9","venueId":"v1","guestName":"Ana","desiredStartAt":"2026-12-23T18:00:00Z",""" +
        """"status":"WAITING","position":1,"createdAt":"...","updatedAt":"..."}"""

    /** Cuántos POST llegaron tras [mandar], con una conexión ya abierta (la que deja cargar la lista) y un corte a medio envío. */
    private fun postsTrasUnCorte(mandar: suspend () -> Unit): Int = runBlocking {
        val antes = server.requestCount
        server.enqueue(MockResponse().setBody("[]"))
        server.enqueue(corte)
        server.enqueue(MockResponse().setBody(anotada))
        api.list().getOrThrow()
        mandar()
        server.requestCount - antes - 1
    }

    @Test
    fun `D5 - si la conexion se corta a medio envio, Agregar no se vuelve a mandar solo`() {
        var r: Result<*>? = null
        assertEquals(1, postsTrasUnCorte { r = api.add(AddToWaitlistRequest(guestName = "Ana", desiredStartAt = "2026-12-23T18:00:00Z")) })
        assertTrue("${r?.exceptionOrNull()}", r?.exceptionOrNull() is IOException)
    }

    @Test
    fun `D5 - con el SERVIDOR mudo se rinde a los 15 s como una reserva, sin poner la caja en Sin conexion`() = runBlocking {
        postsTrasUnCorte { api.add(AddToWaitlistRequest(guestName = "Ana", desiredStartAt = "2026-12-23T18:00:00Z")) }
        assertEquals(5_000 to 10_000, plazos)
        verify(exactly = 0) { bandera.reportServerError() }
        // Conexión nueva: sin reenvío, una guardada que el SERVIDOR ya cerró fallaría.
        server.takeRequest()
        assertEquals(0, server.takeRequest().sequenceNumber)
    }

    @Test
    fun `D5 - control, el mismo corte con el cliente general si manda dos veces`() {
        assertEquals(
            2,
            postsTrasUnCorte { client.newCall(Request.Builder().url(server.url("/alta")).post("{}".toRequestBody()).build()).execute().close() },
        )
    }
}
