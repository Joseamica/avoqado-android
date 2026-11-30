package com.avoqado.pos.payment.presentation

import com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PersistenciaCambiosDeMesaTest {
    private val ahora = 1_800_000_000_000L
    private val diez = CambioDeMesa("p-1", 1_000, 4_000, 5_000, anotadoEnMs = ahora)
    private val veinte = CambioDeMesa("cajon-x", 2_000, 8_000, 10_000, anotadoEnMs = ahora)

    @Test fun `guarda y lee por cuenta y la sucursal es parte de la llave`() {
        val disco = PersistenciaCambiosDeMesa.conLaCuenta(null, "venue-1", "orden-1", ahora) { listOf(diez, veinte) }
        assertEquals(1, JSONObject(disco).getInt("version"))
        assertEquals(listOf(diez, veinte), PersistenciaCambiosDeMesa.deLaCuenta(disco, "venue-1", "orden-1", ahora))
        assertTrue(PersistenciaCambiosDeMesa.deLaCuenta(disco, "venue-2", "orden-1", ahora).isEmpty())
        assertTrue(PersistenciaCambiosDeMesa.deLaCuenta(disco, "venue-1", "orden-2", ahora).isEmpty())
    }

    @Test fun `escribir una cuenta no toca las demas y la lista vacia la quita`() {
        val una = PersistenciaCambiosDeMesa.conLaCuenta(null, "venue-1", "orden-1", ahora) { listOf(diez) }
        val dos = PersistenciaCambiosDeMesa.conLaCuenta(una, "venue-1", "orden-2", ahora) { listOf(veinte) }
        // La lista que recibe [cambiar] es la que ya estaba guardada para esa cuenta.
        val agregado = PersistenciaCambiosDeMesa.conLaCuenta(dos, "venue-1", "orden-1", ahora) { it + veinte }
        assertEquals(listOf(diez, veinte), PersistenciaCambiosDeMesa.deLaCuenta(agregado, "venue-1", "orden-1", ahora))
        val sinLaPrimera = PersistenciaCambiosDeMesa.conLaCuenta(agregado, "venue-1", "orden-1", ahora) { emptyList() }
        assertTrue(PersistenciaCambiosDeMesa.deLaCuenta(sinLaPrimera, "venue-1", "orden-1", ahora).isEmpty())
        assertEquals(listOf(veinte), PersistenciaCambiosDeMesa.deLaCuenta(sinLaPrimera, "venue-1", "orden-2", ahora))
    }

    @Test fun `lo de mas de 12 horas no se lee y la siguiente escritura lo borra de otras cuentas`() {
        val doce = PersistenciaCambiosDeMesa.VIGENCIA_MS
        val disco = PersistenciaCambiosDeMesa.conLaCuenta(null, "venue-1", "orden-1", ahora) { listOf(diez) }
        assertEquals(listOf(diez), PersistenciaCambiosDeMesa.deLaCuenta(disco, "venue-1", "orden-1", ahora + doce))
        assertTrue(PersistenciaCambiosDeMesa.deLaCuenta(disco, "venue-1", "orden-1", ahora + doce + 1).isEmpty())
        // Un reloj movido hacia atrás tampoco lo deja para siempre.
        assertTrue(PersistenciaCambiosDeMesa.deLaCuenta(disco, "venue-1", "orden-1", ahora - doce - 1).isEmpty())

        val despues = ahora + doce + 1
        val otra = PersistenciaCambiosDeMesa.conLaCuenta(disco, "venue-1", "orden-2", despues) { listOf(veinte.copy(anotadoEnMs = despues)) }
        assertEquals(1, JSONObject(otra).getJSONArray("cuentas").length())
    }

    @Test fun `lo ilegible o de otra version vale como vacio y se puede volver a escribir`() {
        for (crudo in listOf("", "no es json", """{"version":2,"cuentas":[]}""", """{"version":1,"cuentas":[{"venue":"venue-1"}]}""",
            """{"version":1,"cuentas":[{"venue":"venue-1","orden":"orden-1","cambios":[{"pago":"","cambio":1,"pagado":1,"recibido":2,"en":1}]}]}""")) {
            assertTrue(crudo, PersistenciaCambiosDeMesa.deLaCuenta(crudo, "venue-1", "orden-1", ahora).isEmpty())
            val nuevo = PersistenciaCambiosDeMesa.conLaCuenta(crudo, "venue-1", "orden-1", ahora) { listOf(diez) }
            assertEquals(listOf(diez), PersistenciaCambiosDeMesa.deLaCuenta(nuevo, "venue-1", "orden-1", ahora))
        }
    }
}
