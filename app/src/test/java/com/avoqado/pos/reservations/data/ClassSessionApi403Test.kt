package com.avoqado.pos.reservations.data

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * D3 (Codex r7 #3): un 403 que no es de nuestra API (Cloudflare, el proxy de la red) es la conexión, no el puesto. Antes el
 * detalle de la clase decía «No tienes permiso» y mandaba a buscar un problema de roles que no existe.
 */
class ClassSessionApi403Test {

    private val storage = mockk<SecureStorage>().also { every { it.venueId } returns "v1" }

    private fun api(cuerpo: String, tipo: String) = ClassSessionApi(
        storage,
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(403)
                .message("Forbidden")
                .body(cuerpo.toResponseBody(tipo.toMediaType()))
                .build()
        }.build(),
    ) { "http://localhost:1/api/v1" }

    @Test
    fun `403 de un intermediario - es falla de conexion, no de permiso`() {
        val error = runBlocking { api("<html>Access denied</html>", "text/html").get("s1") }.exceptionOrNull()
        assertTrue("fue $error", error is IOException)
    }

    @Test
    fun `403 nuestro - sigue diciendo No tienes permiso`() {
        val error = runBlocking { api("""{"error":"Forbidden","message":"Sin permiso"}""", "application/json").get("s1") }
            .exceptionOrNull()
        assertEquals("No tienes permiso para esta acción", error?.message)
    }
}
