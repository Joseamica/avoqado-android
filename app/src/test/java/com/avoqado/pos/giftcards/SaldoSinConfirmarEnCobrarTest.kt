package com.avoqado.pos.giftcards

import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.giftcards.domain.SolicitudDeTarjeta
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.giftcards.presentation.avisoDeSaldoSinConfirmar
import org.junit.Assert.*
import org.junit.Test

/**
 * hz:6855eadb:D1: tras «Lo reviso después» el carrito queda vacío y, sin red, Cobrar no decía nada del cobro con saldo en
 * duda: se podía volver a armar la venta y cobrarla en efectivo (el cliente pagaba dos veces al volver la red).
 */
class SaldoSinConfirmarEnCobrarTest {
    private fun redeem(llave: String, venue: String = "v", cuerpo: String = """{"amount":300.0,"tip":50.0}""",
        mandado: Boolean = true, porTerminar: Boolean = false, porRecuperar: Boolean = false, tipo: String = "GIFT_CARD_REDEEM") =
        SolicitudDeTarjeta(tipo = tipo, llave = llave, venueId = venue, creadaEn = 0L, cuerpo = cuerpo, nuevaCuenta = true,
            mandado = mandado, porTerminar = porTerminar, porRecuperar = porRecuperar, deMostrador = true)

    @Test fun sinCobrosEnDudaNoHayAviso() {
        assertNull(avisoDeSaldoSinConfirmar(emptyList(), "v"))
        assertNull(avisoDeSaldoSinConfirmar(listOf(redeem("a")), null))
    }

    @Test fun unCobroMandadoSinRespuestaDiceSuMontoConPropina() {
        assertEquals(TextosDeTarjetas.saldoSinConfirmar(1, 35000), avisoDeSaldoSinConfirmar(listOf(redeem("a")), "v"))
        assertTrue(TextosDeTarjetas.saldoSinConfirmar(1, 35000).contains(formatMoneyFromCents(35000)))
    }

    @Test fun soloCuentanLosMandadosSinDesenlaceDeEsteNegocio() {
        val fuera = listOf(
            redeem("otro-negocio", venue = "w"),
            redeem("sin-mandar", mandado = false),
            redeem("cobrado-falta-resto", porTerminar = true),
            redeem("rechazado", porRecuperar = true),
            redeem("venta-de-tarjeta", tipo = "GIFT_CARD_SALE"),
        )
        assertNull(avisoDeSaldoSinConfirmar(fuera, "v"))
        assertEquals(TextosDeTarjetas.saldoSinConfirmar(1, 35000), avisoDeSaldoSinConfirmar(fuera + redeem("a"), "v"))
    }

    @Test fun variosSeSumanYLoDiceEnPlural() {
        val filas = listOf(redeem("a"), redeem("b", cuerpo = """{"amount":100.5,"tip":0.0}"""))
        assertEquals(TextosDeTarjetas.saldoSinConfirmar(2, 45050), avisoDeSaldoSinConfirmar(filas, "v"))
        assertNotEquals(TextosDeTarjetas.saldoSinConfirmar(1, 45050), TextosDeTarjetas.saldoSinConfirmar(2, 45050))
    }

    /** Un cuerpo que no se lee no esconde el aviso: el riesgo es el mismo aunque no se sepa el monto. */
    @Test fun cuerpoIlegibleAvisaSinMonto() {
        val aviso = avisoDeSaldoSinConfirmar(listOf(redeem("a", cuerpo = "")), "v")
        assertEquals(TextosDeTarjetas.saldoSinConfirmar(1, null), aviso)
        assertFalse(aviso!!.contains("$"))
    }
}
