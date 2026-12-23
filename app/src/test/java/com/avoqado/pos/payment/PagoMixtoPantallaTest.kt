package com.avoqado.pos.payment

import com.avoqado.pos.payment.domain.TenderTypeOption
import com.avoqado.pos.payment.presentation.Recibido
import com.avoqado.pos.payment.presentation.efectivoAlcanza
import com.avoqado.pos.payment.presentation.metodosDelNegocioEnColumna
import com.avoqado.pos.payment.presentation.montoEditable
import com.avoqado.pos.payment.presentation.montoValidoParaCobrar
import com.avoqado.pos.payment.presentation.recibidoContra
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PagoMixtoPantallaTest {
    @Test fun `editar requiere pago mixto disponible y un saldo positivo`() {
        assertFalse(montoEditable(disponible = false, montoCents = 60_000, porPagarCents = 60_000))
        assertFalse(montoEditable(disponible = true, montoCents = 0, porPagarCents = 0))
        assertTrue(montoEditable(disponible = true, montoCents = 60_000, porPagarCents = 60_000))
    }

    @Test fun `borrar el monto o exceder el saldo permite corregirlo sin habilitar el pago`() {
        for (monto in listOf(0, 60_001)) {
            assertTrue(montoEditable(disponible = true, montoCents = monto, porPagarCents = 60_000))
            assertFalse(montoValidoParaCobrar(monto, porPagarCents = 60_000))
        }
        assertTrue(montoValidoParaCobrar(1, porPagarCents = 60_000))
        assertTrue(montoValidoParaCobrar(60_000, porPagarCents = 60_000))
    }

    // Casilla «Recibí» (v5, 29-nov): compara contra el efectivo que se pide (ya redondeado), no contra el monto tecleado.
    @Test fun `recibido sin dato, con cambio o con faltante`() {
        assertEquals(Recibido.SinDato, recibidoContra(efectivoCents = 2_000, recibidoCents = null))
        assertEquals(Recibido.Devuelve(3_000), recibidoContra(efectivoCents = 2_000, recibidoCents = 5_000))
        assertEquals(Recibido.Devuelve(0), recibidoContra(efectivoCents = 2_000, recibidoCents = 2_000))
        assertEquals(Recibido.Falta(1_000), recibidoContra(efectivoCents = 2_000, recibidoCents = 1_000))
    }

    @Test fun `el efectivo sólo se prepara si alcanza`() {
        assertTrue(efectivoAlcanza(efectivoCents = 2_000, recibidoCents = null))
        assertTrue(efectivoAlcanza(efectivoCents = 2_000, recibidoCents = 2_000))
        assertFalse(efectivoAlcanza(efectivoCents = 2_000, recibidoCents = 1_999))
        // «Recibí» abierta y vacía cuenta como $0, no como exacto (Codex v5 #2).
        assertFalse(efectivoAlcanza(efectivoCents = 2_000, recibidoCents = 0))
        // Con redondeo: piden $20.50 en efectivo y dan $20.00 → no alcanza aunque el monto tecleado sea $20.00.
        assertFalse(efectivoAlcanza(efectivoCents = 2_050, recibidoCents = 2_000))
    }

    @Test fun `la columna de métodos deja fuera el efectivo y respeta el orden del catálogo`() {
        fun tender(nombre: String, base: String, seccion: String, orden: Int) =
            TenderTypeOption(id = nombre, revision = 1, name = nombre, isSystem = false, baseMethod = base,
                captureTip = true, posSection = seccion, displayOrder = orden)
        val catalogo = listOf(
            tender("Transferencia", "BANK_TRANSFER", "MORE", 3),
            tender("Efectivo", "CASH", "PRIMARY", 0),
            tender("Uber Eats", "OTHER", "MORE", 0),
            tender("Vales", "OTHER", "PRIMARY", 5),
        )
        assertEquals(listOf("Vales", "Uber Eats", "Transferencia"), metodosDelNegocioEnColumna(catalogo).map { it.name })
    }
}
