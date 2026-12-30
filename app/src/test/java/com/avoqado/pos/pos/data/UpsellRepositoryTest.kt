package com.avoqado.pos.pos.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

class UpsellRepositoryTest {

    /**
     * hz:afea9bc6:D12 · la tabla de «¿Algo más?» nadie la pide: sale sola al abrir «Cobrar», con ⟳ y cada 5 min, y pide `upsells:read`. A quien no
     * lo tiene, el «no» del servidor le abría «No tienes permiso» o el teclado del PIN encima de la venta.
     */
    @Test
    fun `la tabla de sugerencias se pide marcada como tarea de fondo`() = runTest {
        val pedida = slot<Request>()
        val client = mockk<OkHttpClient> {
            every { newCall(capture(pedida)) } returns mockk<Call> { every { execute() } throws java.io.IOException("sin red") }
        }

        UpsellRepository(mockk(relaxed = true) { every { accessToken } returns "token" }, client, mockk(relaxed = true)).fetchRules("venue-1")

        assertEquals("1", pedida.captured.header(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    /** Con la vuelta de cada 5 min, cambiar de sucursal a media petición deja de ser raro: la tabla de la anterior no pisa la de la nueva. */
    @Test
    fun `la respuesta de la sucursal anterior no pisa las sugerencias de la nueva`() = runTest {
        var generacionDePrueba = 1L
        val sesion = mockk<SecureStorage>(relaxed = true) {
            every { accessToken } returns "token"
            every { generacion } answers { generacionDePrueba }
            every { siSigueLaGeneracion(any(), any()) } answers {
                (firstArg<Long>() == generacionDePrueba).also { if (it) secondArg<() -> Unit>()() }
            }
        }
        val disco = mockk<PayloadCache>(relaxed = true) { coEvery { load(any(), any()) } returns null }
        var cambia = false
        val client = mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                mockk<Call> {
                    every { execute() } answers {
                        if (cambia) generacionDePrueba++
                        Response.Builder().request(Request.Builder().url("https://example.test/").build()).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK").body(tabla(if (cambia) 90 else 20).toResponseBody("application/json".toMediaType())).build()
                    }
                }
            }
        }
        val repo = UpsellRepository(sesion, client, disco)

        repo.fetchRules("venue-1")
        assertEquals(20, repo.holdoutPercent)
        cambia = true
        repo.fetchRules("venue-1")

        assertEquals("la respuesta que llegó tras el cambio se descarta", 20, repo.holdoutPercent)
        coVerify(exactly = 1) { disco.save(any(), any(), any()) }
    }

    private fun tabla(deControl: Int) = """{"success":true,"data":{"rules":[],"holdoutPercent":$deControl}}"""
}
