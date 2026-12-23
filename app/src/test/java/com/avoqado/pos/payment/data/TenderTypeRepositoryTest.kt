package com.avoqado.pos.payment.data

import android.content.Context
import android.content.SharedPreferences
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TenderTypeRepositoryTest {
    @Test
    fun `sucursal nueva sin cache no muestra metodos de la anterior aunque falle la red`() = runBlocking {
        val fixture = Fixture { Respuesta(503) }
        assertEquals(listOf("vale-norte"), fixture.repo.tenderTypes.value.map { it.id })

        fixture.cambiarA(SUR)
        assertEquals(emptyList<String>(), fixture.repo.refresh().map { it.id })
        assertEquals(emptyList<String>(), fixture.repo.tenderTypes.value.map { it.id })
    }

    @Test
    fun `respuesta tardia de Norte no reemplaza el catalogo ya publicado de Sur`() = runBlocking {
        val llegada = CompletableDeferred<Unit>()
        val liberar = CountDownLatch(1)
        val fixture = Fixture { venue ->
            when (venue) {
                NORTE -> {
                    llegada.complete(Unit)
                    check(liberar.await(5, TimeUnit.SECONDS))
                    Respuesta(200, catalogo("actualizado-norte"))
                }

                SUR -> Respuesta(200, catalogo("vale-sur", "transferencia-sur"))
                else -> error("Sucursal inesperada")
            }
        }
        val peticionNorte = async(start = CoroutineStart.UNDISPATCHED) { fixture.repo.refresh() }
        try {
            withTimeout(5_000) { llegada.await() }
            fixture.cambiarA(SUR)
            assertEquals(listOf("vale-sur", "transferencia-sur"), fixture.repo.refresh().map { it.id })
        } finally {
            liberar.countDown()
        }

        withTimeout(5_000) { peticionNorte.await() }
        assertEquals(listOf("vale-sur", "transferencia-sur"), fixture.repo.tenderTypes.value.map { it.id })
    }

    @Test
    fun `una respuesta de la sesion anterior no reemplaza la cache despues de volver a Norte`() = runBlocking {
        val llegada = CompletableDeferred<Unit>()
        val liberar = CountDownLatch(1)
        val fixture = Fixture {
            llegada.complete(Unit)
            check(liberar.await(5, TimeUnit.SECONDS))
            Respuesta(200, catalogo("respuesta-de-la-sesion-anterior"))
        }
        val peticionAnterior = async(start = CoroutineStart.UNDISPATCHED) { fixture.repo.refresh() }
        try {
            withTimeout(5_000) { llegada.await() }
            fixture.cambiarA(SUR)
            fixture.cambiarA(NORTE)
        } finally {
            liberar.countDown()
        }

        withTimeout(5_000) { peticionAnterior.await() }
        assertEquals(listOf("vale-norte"), fixture.repo.tenderTypes.value.map { it.id })
        assertEquals(catalogo("vale-norte"), fixture.cache[NORTE])
    }

    @Test
    fun `D2 una respuesta vieja de la misma sucursal que llega tarde no pisa la nueva`() = runBlocking {
        val llegada = CompletableDeferred<Unit>()
        val liberar = CountDownLatch(1)
        val llamadas = java.util.concurrent.atomic.AtomicInteger()
        val fixture = Fixture {
            if (llamadas.incrementAndGet() == 1) {
                llegada.complete(Unit)
                check(liberar.await(5, TimeUnit.SECONDS))
                Respuesta(200, catalogo("lista-vieja"))
            } else Respuesta(200, catalogo("lista-nueva"))
        }
        val vieja = async(start = CoroutineStart.UNDISPATCHED) { fixture.repo.refresh() }
        try {
            withTimeout(5_000) { llegada.await() }
            assertEquals(listOf("lista-nueva"), fixture.repo.refresh().map { it.id })
        } finally {
            liberar.countDown()
        }

        assertEquals(listOf("lista-nueva"), withTimeout(5_000) { vieja.await() }.map { it.id })
        assertEquals(listOf("lista-nueva"), fixture.repo.tenderTypes.value.map { it.id })
        assertEquals(catalogo("lista-nueva"), fixture.cache[NORTE])
    }

    @Test
    fun `el fallo de red conserva todos los metodos validos de la misma sucursal`() = runBlocking {
        var respuesta = Respuesta(200, catalogo("vale-norte", "transferencia-norte"))
        val fixture = Fixture { respuesta }
        val esperados = listOf("vale-norte", "transferencia-norte")
        assertEquals(esperados, fixture.repo.refresh().map { it.id })

        respuesta = Respuesta(503)
        assertEquals(esperados, fixture.repo.refresh().map { it.id })
        assertEquals(esperados, fixture.repo.tenderTypes.value.map { it.id })
        assertEquals(catalogo("vale-norte", "transferencia-norte"), fixture.cache[NORTE])
    }

    private class Fixture(responder: (String) -> Respuesta) {
        private val context = mockk<Context>()
        private val prefs = mockk<SharedPreferences>()
        private val editor = mockk<SharedPreferences.Editor>(relaxUnitFun = true)
        private val storage = mockk<SecureStorage>()
        private val generacion = MutableStateFlow(1L)
        private var venue = NORTE

        val cache = ConcurrentHashMap(mapOf(NORTE to catalogo("vale-norte")))
        val repo: TenderTypeRepository

        init {
            every { context.getSharedPreferences("avoqado_tender_types", Context.MODE_PRIVATE) } returns prefs
            every { prefs.getString(any(), null) } answers { cache[firstArg<String>()] }
            every { prefs.edit() } returns editor
            every { editor.putString(any(), any()) } answers {
                cache[firstArg<String>()] = secondArg<String>()
                editor
            }
            every { storage.venueId } answers { venue }
            every { storage.selloYAccess() } answers { generacion.value to "token-sintetico" }
            every { storage.generacion } answers { generacion.value }
            every { storage.generacionDeSesion } returns generacion
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val sucursal = request.url.pathSegments[request.url.pathSegments.lastIndex - 1]
                val reply = responder(sucursal)
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(reply.status)
                    .message("Respuesta de prueba")
                    .body(reply.body.toResponseBody())
                    .build()
            }.build()
            repo = TenderTypeRepository(context, storage, client)
        }

        fun cambiarA(sucursal: String) {
            synchronized(storage) {
                venue = sucursal
                generacion.value++
            }
        }
    }

    private data class Respuesta(val status: Int, val body: String = "")

    private companion object {
        const val NORTE = "sucursal-norte"
        const val SUR = "sucursal-sur"

        fun catalogo(vararg metodos: String): String = metodos.joinToString(
            prefix = """{"tenderTypes":[""",
            postfix = "]}",
        ) { id -> """{"id":"$id","revision":1,"name":"$id"}""" }
    }
}
