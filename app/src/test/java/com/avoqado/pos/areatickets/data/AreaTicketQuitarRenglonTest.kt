package com.avoqado.pos.areatickets.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/** hz:310453f8:D2 (founder, 22-dic): quitar un solo producto de un vale, o bajarle piezas, sin que se vaya el vale completo. */
@OptIn(ExperimentalCoroutinesApi::class)
class AreaTicketQuitarRenglonTest {

    private val api = mockk<ApiService>()
    private val storage: SecureStorage = mockk(relaxed = true) { every { venueId } returns VENUE }
    private val session = AreaTicketSession(storage)
    private val repo = AreaTicketRepository(api, storage, session, mockk<PayloadCache>(relaxed = true))

    @Test
    fun `manda la cantidad que queda y la sesion toma lo que contesta el servidor`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        coEvery { api.setAreaTicketLineQuantity(VENUE, "A", "v", "l", PiezasDelRenglonRequest(8)) } returns ok(venta("A", 2, "8"))

        assertEquals("8", repo.fijarPiezas("v", "l", 8).tickets.single().lines.single().quantity)
        assertEquals(2, session.current()?.version)
    }

    @Test
    fun `respuesta perdida - repite la misma cantidad una vez y termina en lo que pidio la cajera`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        var veces = 0
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } coAnswers {
            if (++veces == 1) throw IOException("se perdió la respuesta") else ok(venta("A", 2, "8"))
        }

        repo.fijarPiezas("v", "l", 8)

        coVerify(exactly = 2) { api.setAreaTicketLineQuantity(VENUE, "A", "v", "l", PiezasDelRenglonRequest(8)) }
    }

    @Test
    fun `servidor mudo - dos intentos de cinco segundos y lo dice, sin tocar la copia`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } coAnswers {
            CompletableDeferred<AreaTicketEnvelope<CheckoutData>>().await()
        }

        val error = runCatching { repo.fijarPiezas("v", "l", 8) }.exceptionOrNull() as AreaTicketException

        assertEquals(CAMBIO_DE_VALES_SIN_CONFIRMAR, error.message)
        assertEquals(10_000L, currentTime)
        assertEquals("10", session.current()?.tickets?.single()?.lines?.single()?.quantity)
        coVerify(exactly = 2) { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `lo que el servidor rechaza no se repite`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } throws rechazo(409, "CHECKOUT_SESSION_FROZEN")

        val error = runCatching { repo.fijarPiezas("v", "l", 8) }.exceptionOrNull() as AreaTicketException

        assertEquals(COBRO_YA_EMPEZO, error.code)
        coVerify(exactly = 1) { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `un latido mas nuevo que llego antes no vuelve fallo un cambio que si se hizo`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } coAnswers {
            session.updateIf("A", VENUE, venta("A", 3, "8"))
            ok(venta("A", 2, "8"))
        }

        assertEquals(3, repo.fijarPiezas("v", "l", 8).version)
    }

    @Test
    fun `si mientras contesta ya es otra venta, la respuesta no se aplica a la nueva`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } coAnswers {
            session.clear(); session.update(VENUE, venta("B", 1, "5"))
            ok(venta("A", 2, "8"))
        }

        assertTrue(runCatching { repo.fijarPiezas("v", "l", 8) }.isFailure)
        assertEquals("B", session.current()?.id)
    }

    @Test
    fun `vencida por un corte - el latido la revive y el cambio se hace`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        var veces = 0
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } coAnswers {
            if (++veces == 1) throw rechazo(409, "CHECKOUT_SESSION_STALE") else ok(venta("A", 3, "8"))
        }
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "A", any()) } returns ok(venta("A", 2, "10"))

        assertEquals("8", repo.fijarPiezas("v", "l", 8).tickets.single().lines.single().quantity)
    }

    @Test
    fun `vencida de verdad - se olvida la sesion y se dice que vencio, una sola vez`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } throws rechazo(409, "CHECKOUT_SESSION_STALE")
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "A", any()) } returns ok(venta("A", 2).copy(status = "EXPIRED"))

        val error = runCatching { repo.fijarPiezas("v", "l", 8) }.exceptionOrNull() as AreaTicketException

        assertEquals(SESION_VENCIDA, error.code)
        assertNull(session.current())
        coVerify(exactly = 1) { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `quitar el vale completo repite con la MISMA llave`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        val llaves = mutableListOf<IdempotentRequest>()
        coEvery { api.removeAreaTicketFromCheckout(VENUE, "A", "v", capture(llaves)) } coAnswers {
            if (llaves.size == 1) throw IOException("sin red") else ok(venta("A", 2))
        }

        repo.removeTicket("v")

        assertEquals(2, llaves.size)
        assertEquals(llaves[0], llaves[1])
    }

    @Test
    fun `escanear sobre una sesion que ya quedo vacia y vencio abre otra una sola vez`() = runTest {
        session.update(VENUE, venta("A", 3))
        session.anotarVentaDuena("venta-1")
        var preguntas = 0
        coEvery { api.addAreaTicketToCheckout(VENUE, "A", any()) } throws rechazo(409, "CHECKOUT_SESSION_STALE")
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "A", any()) } coAnswers {
            if (preguntas++ == 0) throw rechazo(409, "CHECKOUT_SESSION_STALE") else ok(venta("A", 4).copy(status = "EXPIRED"))
        }
        coEvery { api.createAreaTicketCheckout(VENUE, any()) } returns ok(venta("B", 1))
        coEvery { api.addAreaTicketToCheckout(VENUE, "B", any()) } returns ok(venta("B", 2, "10"))

        assertEquals("B", repo.addTicket("9000000000017").id)
        assertEquals("venta-1", session.ventaDuena)
        coVerify(exactly = 1) { api.createAreaTicketCheckout(any(), any()) }
    }

    /** hz:4683c57c:D1: si revive o si murió lo prueba `ValesVencidosTest`. */
    @Test
    fun `con vales adentro, vencida y sin poder preguntar no se olvida ni se abre otra`() = runTest {
        session.update(VENUE, venta("A", 3, "10"))
        coEvery { api.addAreaTicketToCheckout(VENUE, "A", any()) } throws rechazo(409, "CHECKOUT_SESSION_STALE")
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "A", any()) } throws IOException("sin red")

        assertTrue(runCatching { repo.addTicket("9000000000017") }.isFailure)

        assertEquals("A", session.current()?.id)
        coVerify(exactly = 0) { api.createAreaTicketCheckout(any(), any()) }
    }

    @Test
    fun `armar manda los renglones de la pantalla, y si cambiaron el siguiente cobro arma sin volver a escanear`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        val pedidos = mutableListOf<MaterializeCheckoutRequest>()
        coEvery { api.materializeAreaTicketCheckout(VENUE, "A", capture(pedidos)) } throws rechazo(409, "CHECKOUT_TICKETS_CHANGED")
        val pantalla = listOf(RenglonEnPantalla("l", 10_000, 0))

        val error = runCatching { repo.materialize(emptyList(), null, null, cobroId = "cobro-1", enPantalla = pantalla) }.exceptionOrNull()

        assertEquals(VALES_CAMBIARON, (error as AreaTicketException).code)
        assertEquals(pantalla, pedidos.single().expectedAreaTicketLines)
        assertNull("no quedó armada por nadie", session.cobroQueLaArmo)

        coEvery { api.materializeAreaTicketCheckout(VENUE, "A", any()) } returns ok(venta("A", 2, "8"))
        repo.materialize(emptyList(), null, null, cobroId = "cobro-2", enPantalla = pantalla)
        coVerify(exactly = 0) { api.cancelAreaTicketCheckout(any(), any(), any()) }
    }

    /** hz:3d4be3d8:D3: el SERVIDOR revisa la firma antes de armar nada; sin esto, el siguiente cobro soltaba el vale y pedía escanearlo otra vez. */
    @Test
    fun `una firma que el SERVIDOR no reconoce no arma nada - tras quitar el descuento se cobra sin volver a escanear`() = runTest {
        session.update(VENUE, venta("A", 1, "10"))
        coEvery { api.materializeAreaTicketCheckout(VENUE, "A", any()) } throws rechazo(400, "AUTO_DISCOUNT_INVALIDO")

        val error = runCatching { repo.materialize(emptyList(), null, null, cobroId = "cobro-1") }.exceptionOrNull()

        assertEquals("AUTO_DISCOUNT_INVALIDO", (error as AreaTicketException).code)
        assertNull("no quedó armada por nadie", session.cobroQueLaArmo)
        coEvery { api.materializeAreaTicketCheckout(VENUE, "A", any()) } returns ok(venta("A", 2, "10"))
        assertEquals(2, repo.materialize(emptyList(), null, null, cobroId = "cobro-2").version)
        coVerify(exactly = 0) { api.cancelAreaTicketCheckout(any(), any(), any()) }
    }

    @Test
    fun `sin renglones de pantalla el campo no viaja, y un servidor viejo no trae los datos nuevos`() {
        val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        assertFalse(json.encodeToString(MaterializeCheckoutRequest("k", emptyList())).contains("expectedAreaTicketLines"))
        val viejo = json.decodeFromString<AreaTicketLine>(
            """{"id":"l","clientLineId":"c","productNameSnapshot":"Jamón","quantity":"10","unitPrice":"10.00","total":"100.00"}""",
        )
        assertNull(viejo.issuedQuantity)
        assertNull(viejo.pieceTotal)
    }

    private fun venta(id: String, version: Int, piezas: String? = null) = AreaTicketCheckout(
        id = id, status = "OPEN", version = version, expiresAt = "2999-01-01T00:00:00Z", createdAt = "2026-12-22T10:00:00Z",
        tickets = listOfNotNull(
            piezas?.let {
                AreaTicket(
                    id = "v", code = "9000000000017", status = "CLAIMED", fulfillmentArea = AreaTicketArea("area-1", "Barra", "PICKUP"),
                    subtotal = "0.00", total = "0.00", issuedAt = "2026-12-22T10:00:00Z",
                    lines = listOf(AreaTicketLine(id = "l", clientLineId = "c", productNameSnapshot = "Bolillo", quantity = it, unitPrice = "10.00", total = "${it.toInt() * 10}.00")),
                )
            },
        ),
        totals = AreaTicketCheckoutTotals("0.00", "0.00", "0.00"),
    )

    private fun ok(c: AreaTicketCheckout) = AreaTicketEnvelope(success = true, data = CheckoutData(c))

    private fun rechazo(status: Int, code: String) = HttpException(
        Response.error<Any>(status, """{"success":false,"error":{"code":"$code","message":"no"}}""".toResponseBody()),
    )

    private companion object { const val VENUE = "venue-1" }
}
