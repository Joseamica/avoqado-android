package com.avoqado.pos.estimates.data

import com.avoqado.pos.estimates.data.model.Estimate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:0ee8cafa:D6: uno cancelado salía como «Borrador», y uno sin cliente, con el nombre en blanco. */
class EstadoYClienteDelPresupuestoTest {
    @Test
    fun `cada estado del SERVIDOR dice el suyo, y uno desconocido no parece borrador`() {
        val esperados = mapOf(
            "DRAFT" to "Borrador", "SENT" to "Enviado", "ACCEPTED" to "Aceptado", "REJECTED" to "Rechazado",
            "CONVERTED" to "Convertido", "EXPIRED" to "Expirado", "CANCELLED" to "Cancelado", "ALGO_NUEVO" to "Otro estado",
        )
        assertEquals(esperados, esperados.mapValues { (estado, _) -> Estimate(id = "e1", status = estado).estimateStatus.label })
    }

    @Test
    fun `un cliente vacio es que no hay cliente`() {
        listOf(null, "", "  ").forEach { assertNull(Estimate(id = "e1", customerName = it).nombreDelCliente) }
        assertEquals("Ana", Estimate(id = "e1", customerName = "Ana").nombreDelCliente)
    }
}
