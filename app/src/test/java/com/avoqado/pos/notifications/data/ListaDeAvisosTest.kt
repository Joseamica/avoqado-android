package com.avoqado.pos.notifications.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.sello
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:9a208117:D1 · la lista de la que sale el número: leer baja y no rebota, y sin red se queda la última. */
class ListaDeAvisosTest {
    private val almacen = mockk<SecureStorage>(relaxed = true) {
        every { selloYAccess() } returns (1L to "llave")
        every { accessToken } returns "llave"
        every { siSigueLaGeneracion(any(), any()) } answers { secondArg<() -> Unit>().invoke(); true }
    }
    private val dosSinLeer = """{"success":true,"data":{"notifications":[{"id":"a","title":"a"},{"id":"b","title":"b"}],"pagination":{"page":1,"limit":50,"total":2,"totalPages":1}}}"""

    private fun cliente(contestar: (Request) -> String): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val pedido = firstArg<Request>()
            mockk<Call> {
                every { execute() } answers {
                    Response.Builder().request(pedido).protocol(Protocol.HTTP_1_1).code(200).message("")
                        .body(contestar(pedido).toResponseBody("application/json".toMediaType())).build()
                }
            }
        }
    }

    private fun NotificationsRepository.sinLeer() = avisos.value?.lista.orEmpty().filter { !it.isRead }.map { it.id }

    @Test
    fun `leer una baja al toque y se lo dice al servidor`() = runBlocking {
        val rutas = mutableListOf<String>()
        val repo = NotificationsRepository(almacen, cliente { rutas += "${it.method} ${it.url}"; dosSinLeer })
        repo.fetchNotifications()
        repo.markAsRead("a")
        assertEquals(listOf("b"), repo.sinLeer())
        assertEquals("PATCH ${ApiConstants.BASE_URL}/mobile/notifications/a/read", rutas.last())
        repo.markAllAsRead()
        assertEquals(emptyList<String>(), repo.sinLeer())
        assertTrue("PATCH ${ApiConstants.BASE_URL}/mobile/notifications/mark-all-read" in rutas)
    }

    @Test
    fun `una consulta que salio antes de leer no regresa el aviso a sin leer`() = runBlocking {
        val salio = CountDownLatch(1)
        val contesta = CountDownLatch(1)
        var consultas = 0
        val repo = NotificationsRepository(almacen, cliente {
            if (it.method == "GET" && ++consultas == 2) { salio.countDown(); contesta.await(5, TimeUnit.SECONDS) }
            dosSinLeer
        })
        repo.fetchNotifications()
        val enCamino = async(Dispatchers.IO) { repo.fetchNotifications() }
        salio.await(5, TimeUnit.SECONDS)
        repo.markAsRead("a")
        contesta.countDown()
        enCamino.await()
        assertEquals(listOf("b"), repo.sinLeer())
    }

    @Test
    fun `una consulta que contesta mientras se marca leido tampoco lo regresa`() = runBlocking {
        lateinit var repo: NotificationsRepository
        repo = NotificationsRepository(almacen, cliente {
            if (it.method == "PATCH") runBlocking { repo.fetchNotifications() }
            dosSinLeer
        })
        repo.fetchNotifications()
        repo.markAsRead("a")
        assertEquals(listOf("b"), repo.sinLeer())
    }

    @Test
    fun `una consulta que coincide con una lectura si trae lo nuevo`() = runBlocking {
        lateinit var repo: NotificationsRepository
        var servidor = dosSinLeer
        repo = NotificationsRepository(almacen, cliente {
            if (it.method == "PATCH") { servidor = dosSinLeer.replace("[{", "[{\"id\":\"nueva\",\"title\":\"n\"},{"); runBlocking { repo.fetchNotifications() } }
            servidor
        })
        repo.fetchNotifications()
        repo.markAsRead("a")
        assertEquals(listOf("nueva", "b"), repo.sinLeer())
    }

    @Test
    fun `una consulta vieja que contesta al ultimo no pisa a la nueva`() = runBlocking {
        val salio = CountDownLatch(1)
        val contesta = CountDownLatch(1)
        var consultas = 0
        val repo = NotificationsRepository(almacen, cliente {
            if (++consultas == 1) { salio.countDown(); contesta.await(5, TimeUnit.SECONDS); dosSinLeer.replace("{\"id\":\"a\",\"title\":\"a\"},", "") } else dosSinLeer
        })
        val vieja = async(Dispatchers.IO) { repo.fetchNotifications() }
        salio.await(5, TimeUnit.SECONDS)
        repo.fetchNotifications()
        contesta.countDown()
        vieja.await()
        assertEquals(listOf("a", "b"), repo.sinLeer())
    }

    @Test
    fun `Marcar todo tambien cubre el que venia en una consulta que ya habia salido`() = runBlocking {
        val conUnaMas = dosSinLeer.replace("[{", "[{\"id\":\"b2\",\"title\":\"n\"},{")
        val salio = CountDownLatch(1)
        val contesta = CountDownLatch(1)
        var consultas = 0
        var todoLeido = false
        val repo = NotificationsRepository(almacen, cliente {
            if (it.method == "PATCH") todoLeido = true
            when {
                it.method == "GET" && ++consultas == 2 -> { salio.countDown(); contesta.await(5, TimeUnit.SECONDS); conUnaMas }
                todoLeido -> conUnaMas.replace("\"title\"", "\"readAt\":\"2026-12-26T00:00:00Z\",\"title\"")
                else -> dosSinLeer
            }
        })
        repo.fetchNotifications()
        val enCamino = async(Dispatchers.IO) { repo.fetchNotifications() }
        salio.await(5, TimeUnit.SECONDS)
        repo.markAllAsRead()
        contesta.countDown()
        enCamino.await()
        assertEquals(emptyList<String>(), repo.sinLeer())
    }

    @Test
    fun `una lista que contesta mientras viaja Marcar todo no se publica`() = runBlocking {
        lateinit var repo: NotificationsRepository
        var durante: List<String>? = null
        var servidor = dosSinLeer
        repo = NotificationsRepository(almacen, cliente {
            if (it.method == "PATCH") {
                servidor = dosSinLeer.replace("[{", "[{\"id\":\"b2\",\"title\":\"n\"},{")
                runBlocking { repo.fetchNotifications() }
                durante = repo.sinLeer()
                servidor = servidor.replace("\"title\"", "\"readAt\":\"2026-12-26T00:00:00Z\",\"title\"")
            }
            servidor
        })
        repo.fetchNotifications()
        repo.markAllAsRead()
        assertEquals("ni un momento", emptyList<String>(), durante)
        assertEquals(emptyList<String>(), repo.sinLeer())
        assertEquals(3, repo.avisos.value?.lista?.size)
    }

    @Test
    fun `dos toques en Marcar todo viajan de uno en uno`() = runBlocking {
        val viajando = java.util.concurrent.atomic.AtomicInteger()
        var juntos = 0
        val repo = NotificationsRepository(almacen, cliente {
            if (it.method == "PATCH") {
                juntos = maxOf(juntos, viajando.incrementAndGet())
                Thread.sleep(150)
                viajando.decrementAndGet()
            }
            dosSinLeer
        })
        repo.fetchNotifications()
        listOf(async(Dispatchers.IO) { repo.markAllAsRead() }, async(Dispatchers.IO) { repo.markAllAsRead() }).forEach { it.await() }
        assertEquals(1, juntos)
        assertEquals(emptyList<String>(), repo.sinLeer())
    }

    @Test
    fun `si el servidor no recibio la lectura, la siguiente consulta dice la verdad`() = runBlocking {
        val repo = NotificationsRepository(almacen, cliente { if (it.method == "PATCH") throw IOException("sin red") else dosSinLeer })
        repo.fetchNotifications()
        repo.markAsRead("a")
        assertEquals("baja al toque", listOf("b"), repo.sinLeer())
        repo.fetchNotifications()
        assertEquals(listOf("a", "b"), repo.sinLeer())
    }

    @Test
    fun `marcar leido sale con el sello de quien toco`() = runBlocking {
        val sellos = mutableListOf<Long?>()
        val repo = NotificationsRepository(almacen, cliente { if (it.method == "PATCH") sellos += it.sello; dosSinLeer })
        repo.fetchNotifications()
        repo.markAllAsRead()
        assertEquals(listOf<Long?>(1L), sellos)
    }

    @Test
    fun `sin red se queda la ultima lista y nada truena`() = runBlocking {
        var hayRed = true
        val repo = NotificationsRepository(almacen, cliente { if (hayRed) dosSinLeer else throw IOException("sin red") })
        repo.fetchNotifications()
        hayRed = false
        repo.fetchNotifications()
        assertEquals(listOf("a", "b"), repo.sinLeer())
    }
}
