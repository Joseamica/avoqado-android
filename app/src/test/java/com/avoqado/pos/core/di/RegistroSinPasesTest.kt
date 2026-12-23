package com.avoqado.pos.core.di

import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.dactilar.DactilarRepository
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.logging.HttpLoggingInterceptor.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Las rutas de entrar nunca registran el cuerpo: lleva contraseña, pase de Google y tokens (hz:6bfcd3a1:D1). */
class RegistroSinPasesTest {
    @Test
    fun `rutas de auth en debug - solo HEADERS`() {
        assertEquals(Level.HEADERS, nivelDeRegistro("/api/v1/mobile/auth/login", true))
        assertEquals(Level.HEADERS, nivelDeRegistro("/api/v1/mobile/auth/google", true))
        assertEquals(Level.HEADERS, nivelDeRegistro("/api/v1/mobile/auth/refresh", true))
    }

    @Test
    fun `otras rutas en debug - BODY`() {
        assertEquals(Level.BODY, nivelDeRegistro("/api/v1/mobile/venues/x", true))
    }

    @Test
    fun `release - NONE siempre`() {
        assertEquals(Level.NONE, nivelDeRegistro("/api/v1/mobile/auth/google", false))
        assertEquals(Level.NONE, nivelDeRegistro("/api/v1/mobile/venues/x", false))
    }

    @Test
    fun `r1 3 - el pago de paquetes del kiosco no registra su cuerpo, con telefono ni correo`() {
        assertEquals(Level.HEADERS, nivelDeRegistro("/api/v1/mobile/venues/v1/kiosk/pack-checkout", true))
        assertEquals(Level.HEADERS, nivelDeRegistro("/api/v1/mobile/venues/v1/kiosk/pack-checkout/cs_1/status", true))
        assertEquals(Level.BODY, nivelDeRegistro("/api/v1/mobile/venues/v1/kiosk/roster", true))
    }

    @Test
    fun `el log de red de dactilar es sólo HEADERS`() {
        listOf(
            "/api/v1/mobile/venues/v1/dactilar",
            "/api/v1/mobile/venues/v1/dactilar/caja",
            "/api/v1/mobile/venues/v1/dactilar/altas",
            "/api/v1/mobile/venues/v1/dactilar/altas/guardar",
            "/api/v1/mobile/venues/v1/dactilar/personas",
            "/api/v1/mobile/venues/v1/dactilar/permiso",
            "/api/v1/mobile/venues/v1/dactilar/cmiztb0000000000000000001",
        ).forEach { assertEquals(it, Level.HEADERS, nivelDeRegistro(it, true)) }
    }

    @Test
    fun `el secreto de la caja y el PIN del alta no quedan en el registro de red`() {
        val servidor = MockWebServer().apply {
            enqueue(MockResponse().setBody("""{"llave":"LLAVE-SECRETA","revision":"r","venceAt":"x","version":1}"""))
            start()
        }
        val lineas = mutableListOf<String>()
        val cliente = OkHttpClient.Builder().addInterceptor(registroDeRed(depuracion = true) { lineas += it }).build()
        try {
            cliente.newCall(
                Request.Builder()
                    .url(servidor.url("/api/v1/mobile/venues/v1/dactilar/altas"))
                    .header(DactilarRepository.ENCABEZADO_CAJA, "SECRETO-DE-LA-CAJA")
                    .post("""{"pinDeLaPersona":"4321"}""".toRequestBody())
                    .build(),
            ).execute().close()

            assertEquals("SECRETO-DE-LA-CAJA", servidor.takeRequest().getHeader(DactilarRepository.ENCABEZADO_CAJA))
            val registro = lineas.joinToString("\n")
            assertTrue("el registro sí se escribió", registro.contains("/dactilar/altas"))
            listOf("SECRETO-DE-LA-CAJA", "4321", "LLAVE-SECRETA").forEach { assertFalse(registro, registro.contains(it)) }
        } finally {
            servidor.shutdown()
            cliente.dispatcher.executorService.shutdown()
        }
    }

    /** Permisos 4e-4 (hz:1c2e2347:D7): el PIN del gerente de una merma viaja en un encabezado al leer y en el cuerpo al registrar. */
    @Test
    fun `el PIN del gerente de una merma no queda en el registro de red`() {
        val servidor = MockWebServer().apply {
            enqueue(MockResponse().setBody("{}"))
            start()
        }
        val lineas = mutableListOf<String>()
        val cliente = OkHttpClient.Builder().addInterceptor(registroDeRed(depuracion = true) { lineas += it }).build()
        try {
            cliente.newCall(
                Request.Builder()
                    .url(servidor.url("/api/v1/mobile/venues/v1/inventory/waste"))
                    .header(ForbiddenInterceptor.AUTORIZACION_ATADA_HEADER, "TOKEN-DEL-ENCABEZADO")
                    .post("""{"idempotencyKey":"folio-1","autorizacion":"TOKEN-DEL-CUERPO"}""".toRequestBody())
                    .build(),
            ).execute().close()

            val llego = servidor.takeRequest()
            assertEquals("TOKEN-DEL-ENCABEZADO", llego.getHeader("X-Autorizacion-Atada"))
            assertTrue(llego.body.readUtf8().contains("TOKEN-DEL-CUERPO"))
            val registro = lineas.joinToString("\n")
            assertTrue("el cuerpo sí se registró", registro.contains("folio-1"))
            listOf("TOKEN-DEL-ENCABEZADO", "TOKEN-DEL-CUERPO").forEach { assertFalse(registro, registro.contains(it)) }
        } finally {
            servidor.shutdown()
            cliente.dispatcher.executorService.shutdown()
        }
    }
}
