package com.avoqado.pos.tables.domain

import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.TableTimeColors
import com.avoqado.pos.tables.presentation.elapsedLabel
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/** Colores de mesa por tiempo: naranja y rojo según la cuenta abierta más vieja de la mesa (plan 2026-12-03, Task 3). */
class ColoresPorTiempoTest {

    private val ahora = Instant.parse("2026-12-03T20:00:00Z").toEpochMilli()
    private fun hace(minutos: Long) = Instant.ofEpochMilli(ahora - minutos * 60_000L).toString()
    private val ajuste = TableTimeColors(enabled = true, orangeMinutes = 45, redMinutes = 90)

    private fun cuenta(id: String, minutos: Long?) = OpenCheckSummary(id = id, createdAt = minutos?.let(::hace))
    private fun mesa(vararg cuentas: OpenCheckSummary, status: String = "OCCUPIED") =
        DiningTable(id = "t1", number = "1", status = status, openOrders = cuentas.toList())

    private fun nivel(mesa: DiningTable, a: TableTimeColors? = ajuste) = nivelDeEspera(mesa, a, ahora)

    @Test
    fun `sin ajuste o apagado no pinta`() {
        assertEquals(NivelDeEspera.NORMAL, nivel(mesa(cuenta("o", 200)), null))
        assertEquals(NivelDeEspera.NORMAL, nivel(mesa(cuenta("o", 200)), ajuste.copy(enabled = false)))
    }

    @Test
    fun `los limites son inclusivos`() {
        assertEquals(NivelDeEspera.NORMAL, nivel(mesa(cuenta("o", 44))))
        assertEquals(NivelDeEspera.NARANJA, nivel(mesa(cuenta("o", 45))))
        assertEquals(NivelDeEspera.NARANJA, nivel(mesa(cuenta("o", 89))))
        assertEquals(NivelDeEspera.ROJO, nivel(mesa(cuenta("o", 90))))
    }

    @Test
    fun `libre y reservada vacia no pintan y reservada con cuenta viva si`() {
        assertEquals(NivelDeEspera.NORMAL, nivel(mesa(status = "AVAILABLE")))
        assertEquals(NivelDeEspera.NORMAL, nivel(mesa(status = "RESERVED")))
        assertEquals(NivelDeEspera.ROJO, nivel(mesa(cuenta("o", 95), status = "RESERVED")))
    }

    @Test
    fun `manda la cuenta mas vieja`() {
        val dos = mesa(cuenta("nueva", 2), cuenta("vieja", 100))
        assertEquals(NivelDeEspera.ROJO, nivel(dos))
        assertEquals("vieja", cuentaMasVieja(dos)?.id)
        assertEquals("1:40", elapsedLabel(cuentaMasVieja(dos)?.let(::horaDeApertura), ahora))
    }

    @Test
    fun `sin hora del servidor usa la hora local de la apertura sin red y con las dos manda la del servidor`() {
        assertEquals(NivelDeEspera.NARANJA, nivel(mesa(OpenCheckSummary(id = "l", abiertaLocalEn = hace(50)))))
        val conLasDos = OpenCheckSummary(id = "o", createdAt = hace(10), abiertaLocalEn = hace(100))
        assertEquals(hace(10), horaDeApertura(conLasDos))
        assertEquals(NivelDeEspera.NORMAL, nivel(mesa(conLasDos)))
    }

    @Test
    fun `hora ilegible o en el futuro no pinta`() {
        assertEquals(NivelDeEspera.NORMAL, nivel(mesa(OpenCheckSummary(id = "o", createdAt = "ayer"))))
        assertEquals(NivelDeEspera.NORMAL, nivel(mesa(cuenta("o", -10))))
    }

    @Test
    fun `sin lista de cuentas usa la cuenta principal`() {
        val soloPuntero = DiningTable(id = "t1", number = "1", status = "OCCUPIED",
            currentOrder = com.avoqado.pos.tables.data.TableOrder(id = "o", orderNumber = "1", createdAt = hace(60)))
        assertEquals("o", cuentaMasVieja(soloPuntero)?.id)
        assertEquals(NivelDeEspera.NARANJA, nivel(soloPuntero))
    }

    @Test
    fun `la etiqueta del lector de pantalla dice el umbral pasado`() {
        assertEquals("Mesa 1, ocupada, 1 hora y 35 minutos, más de 90 minutos",
            FloorLayoutBuilder.tableAccessibilityLabel(mesa(cuenta("o", 95)), ahora, ajuste))
        assertEquals("Mesa 1, ocupada, 50 minutos, más de 45 minutos",
            FloorLayoutBuilder.tableAccessibilityLabel(mesa(cuenta("o", 50)), ahora, ajuste))
        assertEquals("Mesa 1, ocupada, 50 minutos", FloorLayoutBuilder.tableAccessibilityLabel(mesa(cuenta("o", 50)), ahora))
    }
}
