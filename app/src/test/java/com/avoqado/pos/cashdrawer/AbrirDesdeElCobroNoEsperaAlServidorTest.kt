package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.PuertaDelCobro
import com.avoqado.pos.core.domain.RoleManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * vc-r3-final #5 (hz:de3ca3e4:D1): con el SERVIDOR colgado, la hoja «Abrir caja» del cobro esperaba a que `/open` contestara (30 s
 * de lectura) y el cliente se quedaba esperando para pagar. **CAJERA** escribe $500 y toca «Abrir caja» → la apertura queda guardada
 * y en la cola del aparato → la hoja se cierra y el cobro sigue; la subida va aparte, por la cola (la apertura antes que la venta).
 */
class AbrirDesdeElCobroNoEsperaAlServidorTest {

    @Test
    fun `P1 con el servidor colgado abrir desde el cobro regresa en cuanto la apertura queda guardada`() {
        val colgado = CountDownLatch(1)
        val pedidas: MutableList<Request> = Collections.synchronizedList(mutableListOf())
        val client: OkHttpClient = mockk {
            every { newCall(any()) } answers {
                val request = firstArg<Request>()
                pedidas += request
                // El servidor acepta la conexión y no contesta: se suelta al final de la prueba.
                llamadaFalsa().also { call -> every { call.execute() } answers { colgado.await(20, TimeUnit.SECONDS); throw IOException("timeout") } }
            }
        }
        val almacen = AlmacenDelCierre()
        val dao = FakeCashDrawerDao()
        val repo = cashDrawerRepo(dao = dao, client = client, secureStorage = almacen.st)
        val puerta = PuertaDelCobro(repo, mockk<RoleManager>(relaxed = true))

        runBlocking {
            val abrir = async(Dispatchers.Default) { puerta.abrir(50_000, SIN_PAPEL) }
            try {
                assertNotNull("la hoja no espera al servidor", withTimeoutOrNull(3_000) { abrir.await() })
                assertEquals("la caja quedó guardada en el aparato", 50_000, dao.sessions.values.single().startingAmountCents)
                assertEquals("y su apertura, en la cola", dao.sessions.values.single().id, almacen.laCola().single { it.kind == "OPEN" }.sessionId)
                assertTrue("la hoja no tocó la red", pedidas.none { it.url.encodedPath.endsWith("/open") })
            } finally {
                colgado.countDown()
                abrir.await()
            }
            // La subida va aparte (la hoja la lanza sin esperarla): la apertura sale por la cola.
            puerta.subirLaApertura()
            assertTrue("la apertura sí sale al subir", pedidas.any { it.url.encodedPath.endsWith("/open") })
        }
    }
}
