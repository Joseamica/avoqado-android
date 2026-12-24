package com.avoqado.pos.onlineorders

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.transactions.data.TransactionRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/**
 * hz:be9ff982:D1: el SERVIDOR le esconde los pagados que se preparan al llegar a una caja que no diga que los conoce: no salen en «Cuentas» y su
 * cuenta contesta 404. Toda lectura de `GET …/orders` y `GET …/orders/:orderId` lo dice con las dos cabeceras. `online-orders/to-pay` se prueba en
 * [OnlineOrdersRepositoryTest].
 */
class CabecerasDePagadosAlLlegarTest {

    private val peticiones = mutableListOf<Request>()
    private val cliente = OkHttpClient.Builder().addInterceptor(Interceptor { cadena ->
        peticiones += cadena.request()
        Response.Builder().request(cadena.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("""{"success":true,"data":[],"meta":{"total":0,"page":1,"pageCount":1}}""".toResponseBody("application/json".toMediaType())).build()
    }).build()
    private val sesion = mockk<SecureStorage>(relaxed = true) {
        every { userId } returns "ana"
        every { venueId } returns "v1"
        every { accessToken } returns "tok"
        every { selloYAccess() } returns (0L to "tok")
        every { accessSiSigue(0L) } returns "tok"
        every { siSigueLaGeneracion(0L, any()) } returns true
    }
    private val api = Retrofit.Builder().baseUrl("http://127.0.0.1:9/api/v1/").client(cliente)
        .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
        .build().create(ApiService::class.java)

    /** Lo que conteste la lectura no importa aquí: sólo cómo salió la petición. */
    private fun mandada(ruta: String, leer: suspend () -> Unit): Request {
        runBlocking { runCatching { leer() } }
        val r = peticiones.single()
        assertEquals("GET", r.method)
        assertTrue(r.url.encodedPath, r.url.encodedPath.endsWith(ruta))
        assertEquals("1", r.header("x-online-orders-al-llegar"))
        assertEquals("1", r.header("x-online-orders-pagados-al-llegar"))
        assertNull("la de salida es sólo de to-pay", r.header("x-online-orders-salida"))
        return r
    }

    private val lista = "/mobile/venues/v1/orders"
    private val cuenta = "/mobile/venues/v1/orders/o1"

    @Test fun `P1 la lista de Cuentas`() { mandada(lista) { OrdersRepository(sesion, cliente).loadOrders(page = 1, search = null, status = null) } }

    @Test fun `P1 el detalle de Cuentas`() { mandada(cuenta) { OrdersRepository(sesion, cliente).fetchOrderDetail("o1") } }

    @Test fun `P1 la cuenta de una mesa`() { mandada(cuenta) { api.getOrderDetail("v1", "o1") } }

    @Test fun `P1 la cuenta que el plano pide sola sigue en segundo plano`() {
        assertEquals("1", mandada(cuenta) { api.getOrderDetailEnSegundoPlano("v1", "o1") }.header("X-Avoqado-Background"))
    }

    @Test fun `P1 el saldo tras cobrar una parte con tarjeta`() { mandada(cuenta) { OrderRepository(sesion, cliente).saldoDeLaOrden("o1") } }

    @Test fun `P1 el saldo de un pedido en linea`() { mandada(cuenta) { OnlineOrdersRepository(sesion, cliente, mockk(relaxed = true)).saldoDelPedido("o1") } }

    @Test fun `P1 la venta ligada a un cambio`() { mandada(cuenta) { TransactionRepository(sesion, cliente).paymentIdForExchangeOrder("o1", "ana", "v1") } }
}
