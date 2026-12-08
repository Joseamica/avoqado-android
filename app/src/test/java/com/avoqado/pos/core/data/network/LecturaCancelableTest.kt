package com.avoqado.pos.core.data.network

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D6 · Codex A3 #7: el tope de quien llama es real aunque la llamada esté atorada donde `call.cancel()` no llega (renovar la sesión). */
class LecturaCancelableTest {

    private fun clienteQueTarda(ms: Long) = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        Thread.sleep(ms) // como renovar la sesión con otro cliente: `call.cancel()` no lo corta
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("listo".toResponseBody()).build()
    }).build()

    private val req = Request.Builder().url("http://reservas.invalid/r1").build()

    @Test
    fun `cancelar no espera al hilo atorado`() = runBlocking {
        val inicio = System.nanoTime()
        val r = withTimeoutOrNull(200) { clienteQueTarda(3_000).leerCancelable(req) }
        val ms = (System.nanoTime() - inicio) / 1_000_000

        assertNull(r)
        assertTrue("tardó $ms ms", ms < 1_500)
    }

    @Test
    fun `sin cancelar devuelve el codigo y el cuerpo`() = runBlocking {
        assertEquals(200 to "listo", clienteQueTarda(10).leerCancelable(req))
    }
}
