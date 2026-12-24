package com.avoqado.pos.onlineorders

import com.avoqado.pos.onlineorders.data.AccionDeFolio
import com.avoqado.pos.onlineorders.data.LlavesDeAutorizacion
import org.junit.Assert.assertEquals
import org.junit.Test

/** Permisos 4e-1 (hz:1c2e2347:D7): las llaves son texto exacto del SERVIDOR (`llavesDeAutorizacion.ts`) y de la TPV. */
class LlavesDeAutorizacionTest {

    @Test
    fun `ya llego lleva el total en centavos y los beneficios sin repetir y en orden`() {
        assertEquals("pedido-guardado:ya-llego:g1:t9050:qCUPON+PUNTOS", LlavesDeAutorizacion.deYaLlego("g1", "90.5", listOf("PUNTOS", "CUPON", "PUNTOS")))
    }

    @Test
    fun `ya llego sin total ni beneficios lleva guiones`() {
        assertEquals("pedido-guardado:ya-llego:g1:t-:q-", LlavesDeAutorizacion.deYaLlego("g1", null, null))
        assertEquals("pedido-guardado:ya-llego:g1:t-:q-", LlavesDeAutorizacion.deYaLlego("g1", null, emptyList()))
    }

    @Test
    fun `cada accion de folio y el guardado`() {
        assertEquals("pedido-en-linea:aceptar:o1", LlavesDeAutorizacion.deFolio(AccionDeFolio.ACEPTAR, "o1"))
        assertEquals("pedido-en-linea:rechazar:o1", LlavesDeAutorizacion.deFolio(AccionDeFolio.RECHAZAR, "o1"))
        assertEquals("pedido-en-linea:listo:o1", LlavesDeAutorizacion.deFolio(AccionDeFolio.LISTO, "o1"))
        assertEquals("pedido-en-linea:entregado:o1", LlavesDeAutorizacion.deFolio(AccionDeFolio.ENTREGADO, "o1"))
        assertEquals("pedido-en-linea:cancelar:o1", LlavesDeAutorizacion.deFolio(AccionDeFolio.CANCELAR, "o1"))
        assertEquals("pedido-en-linea:preparar:o1", LlavesDeAutorizacion.deFolio(AccionDeFolio.PREPARAR, "o1"))
        assertEquals("pedido-en-linea:ya-llego:o1", LlavesDeAutorizacion.deFolio(AccionDeFolio.YA_LLEGO, "o1"))
        assertEquals("pedido-guardado:cancelar:g1", LlavesDeAutorizacion.deGuardado("g1"))
    }
}
