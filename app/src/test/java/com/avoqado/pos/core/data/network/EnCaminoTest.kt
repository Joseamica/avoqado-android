package com.avoqado.pos.core.data.network

import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** hz:7f6c365e:D4: sólo lo que ESCRIBE detiene el cierre de la pantalla de quien se fue; una lectura se corta. */
class EnCaminoTest {
    private val servidor = MockWebServer()
    private val visto = mutableListOf<Boolean>()
    private val cliente = OkHttpClient.Builder().addInterceptor(EnCamino.escrituras)
        .addInterceptor { visto += EnCamino.hay; it.proceed(it.request()) }.build()

    @After fun cerrar() = servidor.shutdown()

    private fun pedir(armar: Request.Builder.() -> Request.Builder) =
        cliente.newCall(Request.Builder().url(servidor.url("/")).armar().build()).execute().close()

    @Test
    fun `cuenta las escrituras y no las lecturas`() {
        repeat(2) { servidor.enqueue(MockResponse()) }
        pedir { get() }
        pedir { post("{}".toRequestBody()) }
        assertEquals(listOf(false, true), visto)
        assertFalse(EnCamino.hay)
    }

    @Test
    fun `una escritura que falla deja de contar`() {
        servidor.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        runCatching { pedir { delete() } }.exceptionOrNull().let { check(it is IOException) }
        assertFalse(EnCamino.hay)
    }
}
