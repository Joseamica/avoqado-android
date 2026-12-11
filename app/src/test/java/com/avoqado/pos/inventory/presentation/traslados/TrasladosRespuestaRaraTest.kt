package com.avoqado.pos.inventory.presentation.traslados

import com.avoqado.pos.inventory.data.transfers.InterVenueTransferApi
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Codex r1 (hz:def4cf7a:D1): un 504 del intermediario no es un rechazo, y pegar «-Infinity» no cierra el POS. */
class TrasladosRespuestaRaraTest {

    private fun apiQueContesta(code: Int) = InterVenueTransferApi(
        secureStorage = mockk { every { venueId } returns "venue-1" },
        client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body("Gateway Time-out".toResponseBody()).build()
        }.build(),
        baseUrlProvider = { "http://servidor.invalid/api/v1" },
    )

    @Test
    fun `un 502, 503 o 504 se trata como sin conexión, no como un texto en inglés`() = runTest {
        for (code in listOf(502, 503, 504)) {
            assertTrue("$code", apiQueContesta(code).approve("t1").exceptionOrNull() is IOException)
        }
    }

    @Test
    fun `una cantidad que no es un número no truena al pintarse`() {
        assertEquals("Infinity", InterVenueTransfersViewModel.trimNumber(Double.POSITIVE_INFINITY))
        assertEquals("NaN", InterVenueTransfersViewModel.trimNumber(Double.NaN))
    }
}
