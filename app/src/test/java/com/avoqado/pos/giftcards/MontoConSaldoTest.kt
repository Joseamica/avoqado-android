package com.avoqado.pos.giftcards
import com.avoqado.pos.giftcards.domain.*
import org.junit.Assert.*
import org.junit.Test

class MontoConSaldoTest {
    @Test fun montoEsLoMenorDespuesDePropina() {
        for ((entrada, salida) in listOf(
            Triple(30000,50000,0) to Pair(30000,0), Triple(80000,50000,0) to Pair(50000,0),
            Triple(30000,32000,3000) to Pair(29000,3000), Triple(30000,2000,3000) to Pair(2000,0),
            Triple(30000,12000,2000) to Pair(10000,2000))) {
            val r = montoOfrecido(entrada.first, entrada.second, entrada.third)
            assertEquals(salida.first, r.montoCents); assertEquals(salida.second,r.propinaCents)
            assertEquals(if (entrada.third > entrada.second) "El saldo no alcanza para la propina; cobra la propina con otro medio." else null, r.aviso)
        }
    }

    // Fase 2 (hz:ca384958:D3): con un premio combo, sólo la deuda completa. hz:a029cb6b:D26: la propina elegida entra si el saldo alcanza.
    @Test fun conComboYSaldoSuficientePagaTodoConSuPropina() {
        for (saldo in listOf(12000, 11500)) {
            val r = montoOfrecido(10000, saldo, 1500, unSoloPago = true)
            assertEquals(10000, r.montoCents); assertEquals(1500, r.propinaCents); assertNull(r.aviso); assertTrue(r.exacto)
        }
    }
    /** Codex r5 #2: cobraba la venta y la cerraba sin la propina elegida, que ya no se podía registrar. Es un solo pago: todo o nada. */
    @Test fun conComboYSaldoQueNoCubreLaPropinaNoCobraYLoDice() {
        for (saldo in listOf(11499, 10000)) {
            val r = montoOfrecido(10000, saldo, 1500, unSoloPago = true)
            assertEquals(0, r.montoCents); assertEquals(0, r.propinaCents)
            assertEquals(TextosDeTarjetas.SALDO_NO_ALCANZA_PROPINA_COMBO, r.aviso); assertTrue(r.exacto)
        }
    }
    @Test fun conComboYSaldoQueNoAlcanzaNoOfreceElAbono() {
        val r = montoOfrecido(10000, 9000, 0, unSoloPago = true)
        assertEquals(0, r.montoCents); assertTrue(r.exacto)
        assertEquals(TextosDeTarjetas.SALDO_NO_ALCANZA_COMBO, r.aviso)
    }
    /** hz:a029cb6b:D26 (Codex r2 #4): el combo deja la cuenta en $0 y sólo queda la propina: el saldo no la cobra y se dice qué hacer. */
    @Test fun conComboQueCubreTodoLaPropinaVaConOtroMedio() {
        val r = montoOfrecido(0, 10000, 1000, unSoloPago = true)
        assertEquals(0, r.montoCents); assertEquals(0, r.propinaCents)
        assertEquals("El premio cubre toda la cuenta: cobra la propina con otro medio.", r.aviso)
    }
    @Test fun sinComboElAbonoSigueComoHoy() {
        val r = montoOfrecido(10000, 9000, 0)
        assertEquals(9000, r.montoCents); assertFalse(r.exacto)
    }
}
