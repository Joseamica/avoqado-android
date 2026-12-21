package com.avoqado.pos.giftcards

import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.giftcards.domain.LlavesDeTarjetas
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import org.junit.Assert.assertEquals
import org.junit.Test

/** Permisos 4e-3 (hz:1c2e2347:D7): las llaves son las del SERVIDOR letra por letra. */
class LlavesDeTarjetasTest {
    private val orden = "c123456789012345678901234"

    @Test fun `las tres llaves letra por letra`() {
        assertEquals("tarjetas:vender:llave-0001:150000", LlavesDeTarjetas.vender("llave-0001", 150000L))
        assertEquals("tarjetas:cancelar-venta:$orden:operacion-1", LlavesDeTarjetas.cancelarVenta(orden, "operacion-1"))
        assertEquals("tarjetas:liberar-cancelacion:$orden:operacion-1", LlavesDeTarjetas.liberarCancelacion(orden, "operacion-1"))
        assertEquals("tarjetas:vender:llave-0001:99999999999", LlavesDeTarjetas.vender("llave-0001", 99_999_999_999L))
    }

    @Test fun `lo que lee el gerente al vender, sin desbordar`() {
        assertEquals("Vender tarjetas de regalo por ${formatMoney(1500.0)}", LlavesDeTarjetas.textoDeVender(150000L))
        assertEquals("Vender tarjetas de regalo por $999,999,999.99", LlavesDeTarjetas.textoDeVender(99_999_999_999L))
    }

    @Test fun `lo que lee el gerente al cancelar y al liberar, con y sin folio`() {
        assertEquals("Cancelar la venta de tarjetas de regalo #1234", LlavesDeTarjetas.textoDeCancelar("1234"))
        assertEquals("Cancelar la venta de tarjetas de regalo", LlavesDeTarjetas.textoDeCancelar(null))
        assertEquals("Liberar la venta #1234 · Comprobé que el reembolso NO se hizo. Las tarjetas volverán a estar disponibles",
            LlavesDeTarjetas.textoDeLiberar("1234"))
        assertEquals("Liberar la venta · Comprobé que el reembolso NO se hizo. Las tarjetas volverán a estar disponibles",
            LlavesDeTarjetas.textoDeLiberar(null))
    }

    @Test fun `la venta que empezo otra persona dice quien`() {
        assertEquals("Esta venta la empezó Ana: que la retome con su sesión.", TextosDeTarjetas.ventaDeOtraPersona("Ana"))
        assertEquals("Esta venta la empezó otra persona: que la retome con su sesión.", TextosDeTarjetas.ventaDeOtraPersona(null))
        assertEquals("Esta venta la empezó otra persona: que la retome con su sesión.", TextosDeTarjetas.ventaDeOtraPersona(" "))
    }
}
