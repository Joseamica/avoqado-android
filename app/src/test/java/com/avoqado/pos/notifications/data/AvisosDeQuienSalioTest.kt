package com.avoqado.pos.notifications.data

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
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

/**
 * hz:4e87da3e:D8 · tras «Cambiar usuario», la CAJERA B no ve los avisos personales de la CAJERA A.
 *
 * El caso: A tiene avisos cargando → B teclea su PIN y entra → ⚠️ la respuesta tardía de A llenaba la lista compartida y B veía
 * unos segundos los avisos de A. Ahora la lista va sellada con la sesión que la pidió.
 */
class AvisosDeQuienSalioTest {
    @Volatile private var sesionActual = 1L

    private val almacen = mockk<SecureStorage>(relaxed = true) {
        every { selloYAccess() } answers { sesionActual to "llave" }
        every { siSigueLaGeneracion(any(), any()) } answers {
            val sello = firstArg<Long>()
            if (sello == sesionActual) secondArg<() -> Unit>().invoke()
            sello == sesionActual
        }
    }

    private fun avisos(vararg titulos: String) =
        """{"success":true,"data":{"notifications":[${titulos.joinToString(",") { """{"id":"$it","title":"$it","message":"m","type":"X","createdAt":"2026-12-02T00:00:00Z"}""" }}],"unreadCount":${titulos.size}}}"""

    /** Contesta [cuerpo]; [mientrasViaja] corre antes de contestar (p. ej. entra otra persona). */
    private fun cliente(cuerpo: () -> String, mientrasViaja: () -> Unit = {}): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            mockk<Call> {
                every { execute() } answers {
                    mientrasViaja()
                    Response.Builder().request(Request.Builder().url("http://localhost/").build()).protocol(Protocol.HTTP_1_1)
                        .code(200).message("").body(cuerpo().toResponseBody("application/json".toMediaType())).build()
                }
            }
        }
    }

    @Test
    fun `una respuesta que salio con la sesion de A y llega con B adentro no se ensena`() = runTest {
        val repo = NotificationsRepository(almacen, cliente({ avisos("de-A") }, mientrasViaja = { sesionActual = 2L }))

        repo.fetchNotifications()

        assertTrue(repo.notifications.value.isEmpty())
        assertEquals(0, repo.unreadCount)
    }

    @Test
    fun `la lista de A se vacia en cuanto B pide la suya`() = runTest {
        var cuerpo = avisos("de-A-1", "de-A-2")
        var vistoAlPedir: Int? = null
        lateinit var repo: NotificationsRepository
        repo = NotificationsRepository(almacen, cliente({ cuerpo }, mientrasViaja = { vistoAlPedir = repo.notifications.value.size }))
        repo.fetchNotifications()
        assertEquals(2, repo.notifications.value.size)

        sesionActual = 2L
        cuerpo = avisos("de-B")
        repo.fetchNotifications()

        assertEquals("mientras carga lo de B, no se ve lo de A", 0, vistoAlPedir)
        assertEquals(listOf("de-B"), repo.notifications.value.map { it.id })
    }
}
