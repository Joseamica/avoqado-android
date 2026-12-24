package com.avoqado.pos.tables

import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.TableTimeColors
import com.avoqado.pos.tables.presentation.etiquetaDeCuentaSinMesa
import com.avoqado.pos.tables.presentation.etiquetaDeTarjetaDeMesa
import com.avoqado.pos.tables.presentation.textoDeTarjetaDeMesa
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** Codex código r1 #6: con TalkBack, la tarjeta de la lista y la de «Sin mesa» siguen diciendo el importe (y el folio). */
class EtiquetaDelLectorTest {
    private val ahora = 1_800_000_000_000L
    private val hace50 = Instant.ofEpochMilli(ahora - 50 * 60_000L).toString()
    private val cuenta = OpenCheckSummary(id = "o1", total = 80.0, createdAt = hace50)
    private val mesa = DiningTable(id = "t1", number = "7", status = "OCCUPIED", openOrders = listOf(cuenta))

    @Test fun lista_de_mesas_dice_el_importe_con_y_sin_colores() {
        for (ajuste in listOf(TableTimeColors(enabled = true, orangeMinutes = 45, redMinutes = 90), null)) {
            val e = etiquetaDeTarjetaDeMesa(mesa, ahora, ajuste)
            assertTrue(e, e.contains("$80.00"))
        }
        assertTrue(etiquetaDeTarjetaDeMesa(mesa, ahora, TableTimeColors(true, 45, 90)).contains("más de 45 minutos"))
    }

    @Test fun sin_mesa_dice_el_importe_y_el_folio() {
        val e = etiquetaDeCuentaSinMesa(mesa, cuenta, folio = "#A12", nowMs = ahora, ajuste = null)
        assertTrue(e, e.contains("$80.00"))
        assertTrue(e, e.contains("#A12"))
    }

    /** hz:14c40593:D4 (A12): con la cuenta separada, el importe de una sola no es lo que debe la mesa: dice cuántas hay, como el plano. */
    @Test fun con_varias_cuentas_la_tarjeta_dice_cuantas_hay_y_no_el_importe_de_una() {
        val dos = mesa.copy(openOrders = listOf(cuenta, OpenCheckSummary("k", total = 128.7, isProvisional = true, importeSabido = true)))
        assertEquals("2 cuentas · 0:50", textoDeTarjetaDeMesa(dos, ahora))
        assertEquals("en un teléfono, el tiempo va abajo", "2 cuentas\n0:50", textoDeTarjetaDeMesa(dos, ahora, angosta = true))
        assertEquals("Mesa 7, ocupada, 2 cuentas", etiquetaDeTarjetaDeMesa(dos, ahora, null))
    }

    @Test fun con_una_cuenta_la_tarjeta_sigue_diciendo_su_importe() {
        assertEquals("$80.00 · 0:50", textoDeTarjetaDeMesa(mesa, ahora))
        assertEquals("$80.00\n0:50", textoDeTarjetaDeMesa(mesa, ahora, angosta = true))
        assertEquals("$80.00", textoDeTarjetaDeMesa(mesa.copy(openOrders = listOf(cuenta.copy(createdAt = null))), ahora))
        assertEquals("Mesa 7, ocupada, 50 minutos, $80.00", etiquetaDeTarjetaDeMesa(mesa, ahora, null))
        assertEquals("Libre", textoDeTarjetaDeMesa(DiningTable("t2", "8"), ahora))
        assertEquals("Reservada", textoDeTarjetaDeMesa(DiningTable("t2", "8", status = "RESERVED"), ahora))
    }
}
