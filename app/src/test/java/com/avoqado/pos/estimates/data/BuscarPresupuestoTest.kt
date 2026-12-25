package com.avoqado.pos.estimates.data

import com.avoqado.pos.estimates.data.model.Estimate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:2218efb2:D5: con la coma de miles, «1500» dejó de encontrar el presupuesto de $1,500.00. */
class BuscarPresupuestoTest {
    private val presupuesto = Estimate(id = "e1", number = "EST-20261224-001", customerName = "Pérez, Juan", total = 1500.0)

    @Test
    fun `encuentra el importe con o sin coma`() {
        listOf("1500", "1,500", "1500.00", "1,500.00", "$1,500.00", "$1500").forEach {
            assertTrue(it, presupuesto.coincideConBusqueda(it))
        }
        assertTrue(presupuesto.copy(total = 850.0).coincideConBusqueda("850"))
        assertTrue(presupuesto.copy(total = 1234567.5).coincideConBusqueda("1234567.50"))
    }

    @Test
    fun `sigue buscando por cliente y numero, y no trae los demas`() {
        assertTrue(presupuesto.coincideConBusqueda("pérez, j"))
        assertTrue(presupuesto.coincideConBusqueda("20261224"))
        assertFalse(presupuesto.coincideConBusqueda("1600"))
        assertFalse(presupuesto.copy(customerName = null).coincideConBusqueda(","))
    }

    // hz:0ee8cafa:D4: el folio como se ve no encontraba nada, y un espacio al final tampoco.
    @Test
    fun `encuentra por folio como se ve, por correo y por notas, sin fijarse en espacios`() {
        val otro = presupuesto.copy(customerEmail = "Ventas@Ejemplo.mx", notes = "Entregar el Lunes")
        listOf("EST-20261224-001", "est-20261224-001 ", " pérez", "perez", "PÉREZ", "lúnes", "ventas@", "lunes", " 1,500 ").forEach {
            assertTrue(it, otro.coincideConBusqueda(it))
        }
    }
}
