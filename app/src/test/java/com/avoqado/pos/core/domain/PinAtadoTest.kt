package com.avoqado.pos.core.domain

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class PinAtadoTest {
    private var pinPrendido = true
    private var persona: String? = "ana"
    private var generacion = 1L
    private var enLinea = true
    private var respuesta: String? = "tok1"
    private var falla: Exception? = null
    private val pedidos = mutableListOf<Triple<String, String, String>>()

    private val pin = PinAtado(
        pinPrendido = { pinPrendido },
        pedirPin = { permiso, llave, contexto ->
            pedidos += Triple(permiso, llave, contexto)
            falla?.let { throw it }
            respuesta
        },
        persona = { persona },
        generacion = { generacion },
        enLinea = { enLinea },
    )

    private suspend fun pedir(llave: String = "k1", tiene: Boolean = false) = pin.autorizar(llave, "orders:cancel", tiene, "ctx")

    @Test
    fun `con permiso va sin PIN y no pide nada`() = runTest {
        assertEquals(PinAtado.Envio.SinPin, pedir(tiene = true))
        assertEquals(0, pedidos.size)
    }

    @Test
    fun `sin permiso y con PIN prendido pide el PIN y manda el token`() = runTest {
        assertEquals(PinAtado.Envio.ConPin("tok1"), pedir())
        assertEquals(1, pedidos.size)
    }

    @Test
    fun `el teclado recibe el permiso la llave y el contexto exactos`() = runTest {
        pedir("cuenta:cancelar:c1")
        assertEquals(Triple("orders:cancel", "cuenta:cancelar:c1", "ctx"), pedidos.single())
    }

    @Test
    fun `PIN apagado y sin permiso no manda`() = runTest {
        pinPrendido = false
        assertEquals(PinAtado.Envio.NoMandar, pedir())
        assertEquals(0, pedidos.size)
    }

    @Test
    fun `sin red y sin permiso dice SinRed y no abre el teclado`() = runTest {
        enLinea = false
        assertEquals(PinAtado.Envio.SinRed, pedir())
        assertEquals(0, pedidos.size)
    }

    @Test
    fun `teclado cerrado no manda`() = runTest {
        respuesta = null
        assertEquals(PinAtado.Envio.NoMandar, pedir())
    }

    @Test
    fun `fallo al pedir el PIN no manda`() = runTest {
        falla = IllegalStateException("x")
        assertEquals(PinAtado.Envio.NoMandar, pedir())
    }

    @Test
    fun `el PIN guardado de la misma persona se reusa sin pedir otro`() = runTest {
        pedir()
        assertEquals(PinAtado.Envio.ConPin("tok1"), pedir())
        assertEquals(1, pedidos.size)
    }

    @Test
    fun `el PIN guardado se manda aunque ya tenga el permiso`() = runTest {
        pedir()
        assertEquals(PinAtado.Envio.ConPin("tok1"), pedir(tiene = true))
    }

    @Test
    fun `otra persona olvida todos los PIN y vuelve a pedir`() = runTest {
        pedir("k1")
        pedir("k2")
        persona = "beto"
        respuesta = "tok2"
        assertEquals(PinAtado.Envio.SinPin, pedir("k1", tiene = true))
        assertEquals(PinAtado.Envio.ConPin("tok2"), pedir("k2"))
        assertEquals(3, pedidos.size)
    }

    @Test
    fun `cambio la sesion con el teclado abierto olvida los PIN de todas las llaves y no manda`() = runTest {
        val pedidosP = mutableListOf<String>()
        val p = PinAtado(
            pinPrendido = { true },
            pedirPin = { _, llave, _ ->
                pedidosP += llave
                if (llave == "k2") generacion++
                "tok-$llave"
            },
            persona = { persona },
            generacion = { generacion },
            enLinea = { true },
        )
        assertEquals(PinAtado.Envio.ConPin("tok-k1"), p.autorizar("k1", "orders:cancel", false, "ctx"))
        assertEquals(PinAtado.Envio.NoMandar, p.autorizar("k2", "orders:cancel", false, "ctx"))
        // k1 tambien se olvido: vuelve a pedir el PIN
        assertEquals(PinAtado.Envio.ConPin("tok-k1"), p.autorizar("k1", "orders:cancel", false, "ctx"))
        assertEquals(listOf("k1", "k2", "k1"), pedidosP)
        // y el de k2 no quedo guardado
        assertEquals(PinAtado.Envio.NoMandar, p.autorizar("k2", "orders:cancel", false, "ctx"))
    }

    @Test
    fun `con permiso y sin red va sin PIN, el permiso se revisa antes que la red`() = runTest {
        enLinea = false
        assertEquals(PinAtado.Envio.SinPin, pedir(tiene = true))
        assertEquals(0, pedidos.size)
    }

    @Test
    fun `un PIN guardado se manda aunque no haya red`() = runTest {
        pedir()
        enLinea = false
        assertEquals(PinAtado.Envio.ConPin("tok1"), pedir())
        assertEquals(1, pedidos.size)
    }

    @Test
    fun `PIN apagado y sin red dice NoMandar, el PIN apagado se revisa antes que la red`() = runTest {
        pinPrendido = false
        enLinea = false
        assertEquals(PinAtado.Envio.NoMandar, pedir())
        assertEquals(0, pedidos.size)
    }

    @Test
    fun `olvidar una llave hace que el siguiente toque vuelva a pedir el PIN`() = runTest {
        pedir("k1")
        pin.olvidar("k1")
        respuesta = "tok2"
        assertEquals(PinAtado.Envio.ConPin("tok2"), pedir("k1"))
        assertEquals(2, pedidos.size)
    }

    @Test
    fun `olvidar una llave no toca las otras`() = runTest {
        pedir("k1")
        pedir("k2")
        pin.olvidar("k1")
        assertEquals(PinAtado.Envio.ConPin("tok1"), pedir("k2"))
        assertEquals(2, pedidos.size)
    }

    @Test
    fun `olvidarTodo borra todas las llaves`() = runTest {
        pedir("k1")
        pedir("k2")
        pin.olvidarTodo()
        pedir("k1")
        pedir("k2")
        assertEquals(4, pedidos.size)
    }

    @Test
    fun `sello es la generacion de la sesion`() {
        generacion = 7
        assertEquals(7L, pin.sello())
    }
}
