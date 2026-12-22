package com.avoqado.pos.core.data.network

import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * hz:a3cf9914:D28: la autorización pedida al tocar es de su apertura. El sello se toma al tocar; si la sesión ya cambió, no
 * sale teclado; si cambia con el teclado abierto, no hay autorización; el token vence a los 45 s y gastarlo conserva el sello.
 */
class AperturaConPinTest {

    /** Registra el sello de cada llamada y contesta con [respuesta] (que puede mover la generación). */
    private class CoordinadorFalso(
        private val respuesta: (sigue: () -> Boolean) -> String? = { "tok" },
    ) : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        val sellos = mutableListOf<Long>()

        override suspend fun autorizarApertura(permission: String, contexto: String?, sello: Long, sigue: () -> Boolean): String? {
            sellos += sello
            return respuesta(sigue)
        }
    }

    private var generacion = 5L

    @Test
    fun `el sello por default se toma al llamar`() {
        val coordinador = CoordinadorFalso()
        generacion = 9L

        val autorizacion = runBlocking {
            pedirAutorizacion(coordinador, { generacion }, "loyalty:adjust", ahoraNanos = { 123L })
        }

        assertEquals(listOf(9L), coordinador.sellos)
        assertEquals(AutorizacionDeApertura("loyalty:adjust", 9L, "tok", 123L), autorizacion)
    }

    @Test
    fun `con un sello dado y la generacion ya distinta da null sin llamar al coordinador`() {
        val coordinador = CoordinadorFalso()
        generacion = 8L

        val autorizacion = runBlocking { pedirAutorizacion(coordinador, { generacion }, "loyalty:adjust", sello = 7L) }

        assertNull(autorizacion)
        assertEquals("sin teclado", emptyList<Long>(), coordinador.sellos)
    }

    @Test
    fun `con un sello dado y la misma generacion el PIN sale con ese sello`() {
        val coordinador = CoordinadorFalso()
        generacion = 7L

        val autorizacion = runBlocking { pedirAutorizacion(coordinador, { generacion }, "loyalty:adjust", sello = 7L) }

        assertEquals(listOf(7L), coordinador.sellos)
        assertEquals(7L, autorizacion?.sello)
    }

    @Test
    fun `si la generacion sube durante el teclado da null`() {
        var sigueTrasCambiar: Boolean? = null
        val coordinador = CoordinadorFalso { sigue ->
            generacion++
            sigueTrasCambiar = sigue()
            "tok"
        }

        val autorizacion = runBlocking { pedirAutorizacion(coordinador, { generacion }, "loyalty:adjust") }

        assertNull(autorizacion)
        assertEquals("el teclado se entera de que la sesión cambió", false, sigueTrasCambiar)
    }

    @Test
    fun `sin token da null`() {
        val autorizacion = runBlocking { pedirAutorizacion(CoordinadorFalso { null }, { generacion }, "loyalty:adjust") }

        assertNull(autorizacion)
    }

    @Test
    fun `tokenVigente vence a los 45 s y gastada conserva el sello`() {
        val a = AutorizacionDeApertura("loyalty:adjust", 7L, "tok", atNanos = 1_000L)

        assertEquals("tok", a.tokenVigente(1_000L + 44_999_000_000L))
        assertNull(a.tokenVigente(1_000L + 45_000_000_000L))

        val gastada = a.gastada()
        assertNull(gastada.token)
        assertNull(gastada.tokenVigente(1_000L))
        assertEquals(7L, gastada.sello)
        assertEquals("loyalty:adjust", gastada.permiso)
    }
}
