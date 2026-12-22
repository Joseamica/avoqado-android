package com.avoqado.pos.core.data.network

import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.transactions.presentation.formatRefundError
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * hz:a3cf9914:D28: la marca de «se reenvió con el PIN y se perdió la respuesta» viaja en `suppressed` de la MISMA excepción. Los
 * demás lectores (textos, «sin conexión», recargas automáticas, reembolso) deben ver exactamente lo mismo con y sin ella.
 */
class LectoresConLaMarcaTest {

    private val casos: List<() -> IOException> = listOf(
        { SocketTimeoutException("timeout") },
        { ConnectException("Failed to connect") },
        { SesionSinRenovar("servidor:503") },
        { IOException("unexpected end of stream") },
    )

    private fun marcada(e: IOException) = e.apply { addSuppressed(EnviadoConAutorizacion) }

    @Test
    fun `con y sin la marca los lectores dicen lo mismo`() {
        for (nueva in casos) {
            val sin = nueva()
            val con = marcada(nueva())
            val nombre = sin.javaClass.simpleName
            assertEquals(nombre, ServerErrorText.humanize(sin), ServerErrorText.humanize(con))
            assertEquals(nombre, ServerErrorText.isOffline(sin), ServerErrorText.isOffline(con))
            assertEquals(nombre, FalloDeLectura.de(sin), FalloDeLectura.de(con))
            assertEquals(nombre, ClaseDeFallo.de(sin), ClaseDeFallo.de(con))
            assertEquals(nombre, formatRefundError(sin, null), formatRefundError(con, null))
        }
    }

    @Test
    fun `sinConfirmarTrasAutorizar sólo con la marca`() {
        for (nueva in casos) {
            assertFalse(nueva().sinConfirmarTrasAutorizar())
            assertTrue(marcada(nueva()).sinConfirmarTrasAutorizar())
        }
    }

    @Test
    fun `la marca se encuentra tambien en la causa (copia de la pila de corrutinas)`() {
        val copia = IOException("unexpected end of stream", marcada(IOException("unexpected end of stream")))
        assertTrue(copia.sinConfirmarTrasAutorizar())
    }

    private fun http(code: Int, conMarca: Boolean): HttpException {
        val cuerpo = """{"message":"x"}""".toResponseBody()
        val crudo = okhttp3.Response.Builder()
            .code(code).message("x").protocol(okhttp3.Protocol.HTTP_1_1)
            .request(okhttp3.Request.Builder().url("http://127.0.0.1/").build())
            .headers(if (conMarca) headersOf(ForbiddenInterceptor.CON_AUTORIZACION_HEADER, "1") else headersOf())
            .build()
        return HttpException(Response.error<Any>(cuerpo, crudo))
    }

    @Test
    fun `un 502 a 504 marcado es sin confirmar - un 409 o 403 marcado no - sin marca nunca`() {
        for (code in 502..504) {
            assertTrue("$code", http(code, conMarca = true).sinConfirmarTrasAutorizar())
            assertFalse("$code", http(code, conMarca = false).sinConfirmarTrasAutorizar())
        }
        assertFalse(http(409, conMarca = true).sinConfirmarTrasAutorizar())
        assertFalse(http(403, conMarca = true).sinConfirmarTrasAutorizar())
        assertFalse(http(500, conMarca = true).sinConfirmarTrasAutorizar())
    }

    @Test
    fun `otro error cualquiera no es sin confirmar`() {
        assertFalse(IllegalStateException("x").sinConfirmarTrasAutorizar())
    }

    /**
     * Revisión de la Tarea 5: las reservas leen `suppressed` para saber si OkHttp ya probó otra conexión (ese intento pudo llegar:
     * dudosa). La marca sola no es otro intento: una escritura de reserva que se reenvía con el PIN y no conecta sigue siendo «sin red».
     */
    @Test
    fun `reservas - la marca sola no vuelve dudosa una peticion que no conecto, otro intento de OkHttp si`() = runTest {
        val api: ReservationApi = mockk()
        val dao: PendingReservationActionDao = mockk { every { pendingCount() } returns kotlinx.coroutines.flow.flowOf(0) }
        val red: ConnectivityMonitor = mockk { every { isOnline() } returns true }
        val repo = ReservationRepository(api, dao, red)
        coEvery { api.releer(any()) } returns Result.failure(IOException("sin relectura en esta prueba"))
        val noConecto: List<() -> IOException> = listOf(
            { ConnectException("Failed to connect") },
            { UnknownHostException("api") },
            { SSLHandshakeException("handshake") },
        )
        for (nueva in noConecto) {
            val otroIntento = { e: IOException -> e.apply { addSuppressed(ConnectException("ruta anterior")) } }
            val casos = listOf(
                "sin nada" to (nueva() to ReservationRepository.OfflineRequiredException::class.java),
                "sólo la marca" to (marcada(nueva()) to ReservationRepository.OfflineRequiredException::class.java),
                "otro intento de OkHttp" to (otroIntento(nueva()) to ReservationRepository.UnknownOutcomeException::class.java),
                "otro intento y la marca" to (marcada(otroIntento(nueva())) to ReservationRepository.UnknownOutcomeException::class.java),
            )
            for ((caso, par) in casos) {
                val (falla, esperada) = par
                coEvery { api.confirm("r1", any()) } returns Result.failure(falla)
                val e = repo.runAction("r1", ReservationAction.CONFIRM).exceptionOrNull()
                assertTrue("${falla.javaClass.simpleName} $caso: $e", esperada.isInstance(e))
            }
        }
    }
}
