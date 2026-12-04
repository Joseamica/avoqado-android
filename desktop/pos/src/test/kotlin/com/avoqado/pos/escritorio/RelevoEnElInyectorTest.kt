package com.avoqado.pos.escritorio

import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.TokenRefreshAuthenticator
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * hz:5e806e4b:D7 (B′) en WINDOWS: el cliente principal que sale del inyector de escritorio lleva el MISMO autenticador y la MISMA
 * sesión (con su contador de relevos) que `AuthRepository`. Con un servidor de verdad que contesta lo que contesta el SERVIDOR a
 * una llave que cerró un relevo por PIN (401 con `code: SESSION_SWITCHED_USER`, también al renovar).
 */
class RelevoEnElInyectorTest {
    private val renovaciones = AtomicInteger()
    private val servidor: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { intercambio ->
            intercambio.use {
                val renovar = it.requestURI.path.endsWith("/auth/refresh")
                if (renovar) renovaciones.incrementAndGet()
                val cuerpo = ("""{"message":"${if (renovar) "Tu sesión ya no es válida." else "Sesión cerrada."}",""" +
                    """"code":"SESSION_SWITCHED_USER"}""").toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(401, cuerpo.size.toLong())
                it.responseBody.write(cuerpo)
            }
        }
        start()
    }
    private val base = "http://127.0.0.1:${servidor.address.port}/api/v1"

    private val inyector = run {
        val carpeta = Files.createTempDirectory("Avoqado POS relevo ñ")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Inyector.crear(actividad, servidor = base).also { Escritorio.instalar(actividad, it) }
    }
    private val almacen = inyector.getInstance(SecureStorage::class.java).apply {
        userId = "staff-maria"
        venueId = "v1"
        updateTokens(accessToken = "access-maria", refreshToken = "r-maria")
    }
    private val principal = inyector.getInstance(OkHttpClient::class.java)

    init {
        inyector.getInstance(TokenRefreshAuthenticator::class.java).refreshBaseUrl = base
    }

    @AfterTest fun apagar() = servidor.stop(0)

    private fun consulta(): Int =
        principal.newCall(Request.Builder().url("$base/mobile/venues/v1/orders").build()).execute().use { it.code }

    @Test fun `el cliente principal y AuthRepository comparten el autenticador y la sesion con su contador`() {
        assertSame(inyector.getInstance(TokenRefreshAuthenticator::class.java), principal.authenticator)
        val deAuth = AuthRepository::class.java.getDeclaredField("secureStorage").apply { isAccessible = true }
            .get(inyector.getInstance(AuthRepository::class.java))
        assertSame(almacen, deAuth, "AuthRepository sube el contador en la MISMA sesión que lee el autenticador")
    }

    @Test fun `con un relevo en curso el 401 marcado no renueva ni cierra y al terminar sin instalar se cierra`() {
        almacen.empezarRelevo()
        assertEquals(401, consulta())
        assertEquals(0, renovaciones.get(), "no renueva la sesión que el SERVIDOR cerró por el relevo")
        assertEquals("r-maria", almacen.refreshToken, "nadie sale a «Iniciar sesión» a media entrada")

        almacen.terminarRelevo()
        assertNull(almacen.refreshToken, "el relevo terminó sin instalar a nadie: se cierra, como hoy")
    }

    @Test fun `sin relevo en curso el 401 marcado cierra como hoy`() {
        assertEquals(401, consulta())
        assertEquals(1, renovaciones.get())
        assertNull(almacen.refreshToken)
    }
}
