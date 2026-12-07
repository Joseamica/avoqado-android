package com.avoqado.pos.tables

import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.TableTimeColors
import com.avoqado.pos.tables.presentation.etiquetaDeCuentaSinMesa
import com.avoqado.pos.tables.presentation.etiquetaDeTarjetaDeMesa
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
}
