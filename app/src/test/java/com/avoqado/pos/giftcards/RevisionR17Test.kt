package com.avoqado.pos.giftcards

import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.*
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RevisionR17Test {
    @Test fun resolutorRecreadoRespeta429SesentaYLuegoMismosBytes() = runTest {
        val prefs = SolicitudesDeTarjetaTest.Preferencias().apply {
            values["venueId"]="a"; values["userId"]="staff"; values["accessToken"]="fixture"
        }
        val storage = prefs.almacen()
        val store = SolicitudesDeTarjetaStore(storage)
        val posts = java.util.Collections.synchronizedList(mutableListOf<String>())
        val gets = java.util.Collections.synchronizedList(mutableListOf<String>())
        // Cada petición se contesta en el mismo hilo: el reloj de la prueba no avanza con una a medias.
        val mismoHilo = mockk<java.util.concurrent.ExecutorService> { every { execute(any()) } answers { firstArg<Runnable>().run() } }
        val client = OkHttpClient.Builder().dispatcher(Dispatcher(mismoHilo)).addInterceptor { chain ->
            val request = chain.request()
            val body: String
            val status: Int
            if (request.method == "POST") {
                val bytes = okio.Buffer(); request.body!!.writeTo(bytes); posts.add(bytes.readUtf8())
                status = if (posts.size == 1) 429 else 503
                body = if (status == 429) """{"code":"RATE_LIMITED","message":"Espera","retryAfter":60}""" else """{"message":"temporal"}"""
            } else {
                gets.add(request.url.encodedPath); status=200
                body="""{"success":true,"data":{"found":false}}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val repo = GiftCardsRepository(client, storage)
        val dao=mockk<PendingPaymentDao> { coEvery { forVenue(any()) } returns emptyList() }
        val local=CobrosLocalesDeLaCuenta(dao,storage,store)
        val primero=CobroConSaldoCoordinator(repo,store,storage,local)
        val antes = System.currentTimeMillis()
        assertTrue(primero.cobrar("a","o",PruebaDeTarjeta.Codigo("fixture"),8000,0) is DesenlaceDeCobro.Reintentable)
        val inicial=posts.single(); val key=Json.parseToJsonElement(inicial).jsonObject["idempotencyKey"]!!.jsonPrimitive.content
        // Reabrir el diario y el motor pierde toda espera volátil del ViewModel.
        val reabierto=spyk(SolicitudesDeTarjetaStore(storage))
        val plazo = reabierto.reenviarDesde(key)!!
        assertTrue("El plazo guardado son los 60 s del servidor", plazo in antes+60_000..System.currentTimeMillis()+60_000)
        // La app compara el plazo con System.currentTimeMillis(), que no se puede adelantar: se le acerca lo que avanza el reloj de la prueba.
        // Sigue saliendo de lo guardado: sin plazo en el diario, reenvía.
        every { reabierto.reenviarDesde(key) } answers { callOriginal()?.let { it-plazo+60_000-testScheduler.currentTime+System.currentTimeMillis() } }
        val segundo=CobroConSaldoCoordinator(repo,reabierto,storage,CobrosLocalesDeLaCuenta(dao,storage,reabierto))
        val red=mockk<ConnectivityMonitor> {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns MutableStateFlow(true)
        }
        advanceTimeBy(4000) // el motor se reabre a los 4 s: consulta en 4, 9, 14… 59 y 64 s
        ResolutorDeSolicitudesDeTarjeta(repo,reabierto,storage,red,segundo).enElReloj(this).start()
        advanceTimeBy(56_000); runCurrent()
        assertEquals("Consultar por la misma llave sí está permitido", List(12) { true }, gets.map { it.endsWith("/payments/$key") })
        assertEquals("El fondo no reenvía antes de retryAfter=60",1,posts.size)
        advanceTimeBy(4000); runCurrent()
        assertEquals("Vencido el plazo se permite un solo reenvío",2,posts.size)
        assertEquals(inicial,posts[1])
        assertEquals(inicial,reabierto.delNegocio("a").single().cuerpo)
    }
}
