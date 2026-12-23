package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Permisos 4e-2 (hz:1c2e2347:D7): «Regresar el saldo y cancelar» con el PIN del gerente. Sin `giftCards:redeem` y con el PIN prendido, la
 * cajera lo puede hacer con el PIN atado a ESTA cuenta y a un tope (lo que el SERVIDOR dijo que hay en tarjetas de regalo). El tope que
 * cuenta es el más nuevo al tocar «Regresar»; la respuesta perdida conserva llave y PIN; «ya no sirve» pide otro y relee la cuenta.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RegresarSaldoConPinTest {
    @get:Rule val main = MainDispatcherRule()
    private lateinit var f: PaymentFlowConSaldoTest
    private val teclados = mutableListOf<Triple<String, String?, String?>>()
    private var tokens = mutableListOf("tok-1", "tok-2", "tok-3")
    private var alTeclear: () -> Unit = {}
    private val gerente = mockk<ManagerOverrideCoordinator> {
        coEvery { preauthorize(any(), any(), any()) } answers {
            teclados += Triple(firstArg(), secondArg(), thirdArg())
            alTeclear()
            true
        }
        every { tomarPreautorizado(any(), any()) } answers { tokens.removeAt(0) }
    }

    @Before fun preparar() {
        f = PaymentFlowConSaldoTest(); f.setUp()
        every { f.roles.canRedeemGiftCards } returns false
    }
    @After fun cerrar() = f.tearDown()

    private fun vm(pinPrendido: Boolean = true) = f.vm(orderId = "o", pinPrendido = pinPrendido, coordinador = gerente)
    private fun responde(status: Int = 200, cuerpo: String = """{"success":true,"data":{"cancelled":true}}""") =
        f.server.enqueue(MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(cuerpo))
    private fun cuerpo(): JsonObject = Json.parseToJsonElement(f.server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
    private fun texto(o: JsonObject, campo: String) = o[campo]?.toString()?.trim('"')
    private fun generacion(valor: Long) =
        SecureStorage::class.java.getDeclaredField("generacion").apply { isAccessible = true }.setLong(f.storage, valor)

    private val yaNoSirve = """{"success":false,"code":"AUTORIZACION_NO_SIRVE","message":"La autorización ya no sirve para esta cuenta. Pide el PIN otra vez."}"""

    @Test fun `PIN apagado y sin permiso no se ofrece`() = runTest {
        val m = vm(pinPrendido = false)
        assertFalse(m.ofreceRegresarSaldo(1, false))
        assertFalse(m.ofreceRegresarSaldo(1, false, 15000))
        assertFalse(m.prepararRegresoDeSaldo("o", 1, false, 15000))
    }

    @Test fun `PIN prendido y sin permiso se ofrece solo con el saldo que dio el servidor`() = runTest {
        val m = vm()
        assertTrue(m.ofreceRegresarSaldo(1, false, 15000))
        assertFalse("Servidor viejo: sin el saldo no hay tope para el PIN", m.ofreceRegresarSaldo(1, false, null))
        assertFalse(m.ofreceRegresarSaldo(1, false, 0))
        assertFalse(m.ofreceRegresarSaldo(1, true, 15000))
        assertFalse(m.ofreceRegresarSaldo(0, false, 15000))
        assertFalse(m.prepararRegresoDeSaldo("o", 1, false, null))
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
    }

    @Test fun `pide el PIN atado a la cuenta y al tope y lo manda con su sello`() = runTest {
        generacion(5)
        val m = vm()
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
        responde()
        assertTrue(m.regresarSaldoYCancelar(15000))
        assertEquals(listOf(Triple("giftCards:redeem", "cuenta:regresar-saldo-y-cancelar:o:15000",
            "Regresar hasta $150.00 a las tarjetas de regalo y cancelar la cuenta")), teclados)
        val enviado = cuerpo()
        assertTrue(texto(enviado, "operationKey")!!.length in 8..128)
        assertEquals("tok-1", texto(enviado, "autorizacion"))
        assertEquals("15000", texto(enviado, "hastaCentavos"))
        assertEquals(listOf<Long?>(5L), f.sellos)
    }

    @Test fun `el tope mas nuevo al tocar decide la llave y el texto`() = runTest {
        val m = vm()
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
        responde()
        // El detalle nuevo llegó con el diálogo abierto: $200.00 en tarjetas.
        assertTrue(m.regresarSaldoYCancelar(20000))
        assertEquals("cuenta:regresar-saldo-y-cancelar:o:20000", teclados.single().second)
        assertEquals("Regresar hasta $200.00 a las tarjetas de regalo y cancelar la cuenta", teclados.single().third)
        assertEquals("20000", texto(cuerpo(), "hastaCentavos"))
    }

    @Test fun `la mesa o la sucursal cambiaron mientras el gerente tecleaba - no sale nada`() = runTest {
        val original = TableSession.Active("t", "1", null, "o", "ORD", 1, 10000, TableSession.Mode.ORDERING)
        val enviadas = mutableListOf<Int>()
        for (caso in listOf("otra cuenta", "contexto", "sucursal")) {
            f.session.clear(); f.session.sincronizarContexto("staff", "a"); f.session.start(original, "a")
            val m = vm()
            assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
            alTeclear = {
                when (caso) {
                    "otra cuenta" -> f.session.start(original.copy(orderId = "otra"), "a")
                    "contexto" -> { f.session.clear(); f.session.sincronizarContexto("staff", "a"); f.session.start(original, "a") }
                    else -> f.storage.venueId = "b"
                }
            }
            val antes = f.server.requestCount
            responde()
            assertFalse(m.regresarSaldoYCancelar(15000))
            enviadas += f.server.requestCount - antes
            f.storage.venueId = "a"
        }
        assertEquals(listOf(0, 0, 0), enviadas)
    }

    @Test fun `sin respuesta el reintento manda la misma llave y el mismo PIN sin pedirlo otra vez`() = runTest {
        val m = vm()
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
        responde(503, """{"success":false}""")
        assertFalse(m.regresarSaldoYCancelar(15000))
        assertEquals(TextosDeTarjetas.REGRESO_SIN_CONFIRMAR, m.cancelFailure.value)
        // QA en la SAMSUNG (21-dic): el reintento de conexión borraba el «Sin conexión» y la cajera se quedaba sin aviso.
        f.reachable.value = false; runCurrent(); f.reachable.value = true; runCurrent()
        assertEquals("Al volver la red sigue sin saberse si el saldo regresó", TextosDeTarjetas.REGRESO_SIN_CONFIRMAR, m.cancelFailure.value)
        responde()
        assertTrue(m.regresarSaldoYCancelar(15000))
        assertEquals(1, teclados.size)
        val a = cuerpo(); val b = cuerpo()
        assertEquals(a, b)
        assertEquals("tok-1", texto(b, "autorizacion"))
    }

    // Codex código 4e-2 r1 #2: el 429 propio del SERVIDOR frena antes de gastar el PIN: el siguiente toque lo reusa.
    @Test fun `un 429 del servidor conserva la llave y el PIN`() = runTest {
        val m = vm()
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
        responde(429, """{"success":false,"code":"RATE_LIMITED","message":"Espera un momento"}""")
        assertFalse(m.regresarSaldoYCancelar(15000))
        responde()
        assertTrue(m.regresarSaldoYCancelar(15000))
        assertEquals(1, teclados.size)
        val a = cuerpo(); val b = cuerpo()
        assertEquals(a, b)
        assertEquals("tok-1", texto(b, "autorizacion"))
    }

    @Test fun `autorizacion que ya no sirve - dice el motivo, relee la cuenta y el siguiente toque pide otro PIN`() = runTest {
        val m = vm()
        var lecturas = 0
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
        responde(403, yaNoSirve)
        assertFalse(m.regresarSaldoYCancelar(15000) { lecturas++ })
        assertEquals("La autorización ya no sirve para esta cuenta. Pide el PIN otra vez.", m.cancelFailure.value)
        assertEquals("Se vuelve a leer la cuenta para tener el saldo de ahora", 1, lecturas)
        // El rechazo es definitivo: con el mismo tope se pide otro PIN.
        responde()
        assertTrue(m.regresarSaldoYCancelar(15000) { lecturas++ })
        assertEquals(2, teclados.size)
        cuerpo()
        assertEquals("tok-2", texto(cuerpo(), "autorizacion"))
        assertEquals("Un cobro que sí salió no relee", 1, lecturas)
    }

    @Test fun `otro rechazo no relee la cuenta`() = runTest {
        val m = vm()
        var lecturas = 0
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
        responde(409, """{"success":false,"code":"ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE","message":"Ocupada"}""")
        assertFalse(m.regresarSaldoYCancelar(15000) { lecturas++ })
        assertEquals("Ocupada", m.cancelFailure.value)
        assertEquals(0, lecturas)
    }

    @Test fun `con el permiso no pide PIN y manda el cuerpo de hoy`() = runTest {
        every { f.roles.canRedeemGiftCards } returns true
        val m = vm()
        assertTrue(m.ofreceRegresarSaldo(1, false))
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
        responde()
        assertTrue(m.regresarSaldoYCancelar(15000))
        assertTrue(teclados.isEmpty())
        assertEquals(setOf("operationKey"), cuerpo().keys)
        assertEquals(listOf<Long?>(null), f.sellos)
    }

    @Test fun `PIN apagado y sin permiso - tocar Regresar no manda nada`() = runTest {
        val m = vm()
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
        // El gerente lo apaga con la ventana ya abierta.
        (m.pinDeGerentePrendido as MutableStateFlow).value = false
        responde()
        assertFalse(m.regresarSaldoYCancelar(15000))
        assertEquals(0, f.server.requestCount)
        assertTrue(teclados.isEmpty())
    }

    @Test fun `cambio la sesion con la peticion en camino - olvida el PIN y no dice nada`() = runTest {
        generacion(5)
        val m = vm()
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
        f.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                generacion(6)
                return MockResponse().setHeader("Content-Type", "application/json").setBody("""{"success":true,"data":{"cancelled":true}}""")
            }
        }
        assertFalse(m.regresarSaldoYCancelar(15000))
        assertNull(m.cancelFailure.value)
        assertTrue(m.regresarSaldoYCancelar(15000))
        assertEquals("El PIN de antes se tiró: se pidió otro", 2, teclados.size)
    }

    @Test fun `sin red no abre el teclado`() = runTest {
        val m = vm()
        assertTrue(m.prepararRegresoDeSaldo("o", 1, false, 15000))
        f.connected.value = false
        assertFalse(m.regresarSaldoYCancelar(15000))
        assertEquals(TextosDeTarjetas.SIN_RED, m.cancelFailure.value)
        assertTrue(teclados.isEmpty())
        assertEquals(0, f.server.requestCount)
    }
}
