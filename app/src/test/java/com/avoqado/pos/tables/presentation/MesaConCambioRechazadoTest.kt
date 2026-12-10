package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.tables.data.OrderDetail
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:d8f737a3:D1 (9-dic): con un cambio que el SERVIDOR rechazó, «Pagar» y la pre-cuenta decían «cuando se sincronicen». Un rechazo
 * no se sincroniza nunca: sale cuando un gerente lo marca resuelto en «Operaciones por revisar», y el aviso tiene que decir eso.
 */
class MesaConCambioRechazadoTest {

    private val cheque = OrderDetail(id = "o1", orderNumber = "ORD-1", paymentStatus = "PENDING", items = emptyList())
    private val rechazado = TrabajoSinResolver(1, 1, setOf("UPDATE_DETAILS"), 0)
    private val enCamino = TrabajoSinResolver(1, 0, setOf("UPDATE_DETAILS"), 0)

    private val cobro = "Esta mesa tiene un cambio que el servidor rechazó: un gerente lo resuelve en Operaciones por revisar antes de cobrarla."
    private val preCuenta =
        "Esta mesa tiene un cambio que el servidor rechazó: un gerente lo resuelve en Operaciones por revisar antes de imprimir la pre-cuenta."

    @Test
    fun `Pagar con un cambio rechazado manda con el gerente, no a esperar`() {
        for (provisional in listOf(false, true)) {
            assertEquals(cobro, motivoParaNoCobrarLaMesa(provisional, cheque, "o1", true, false, false, rechazado))
            // Rechazado MÁS otro por subir: el rechazado sigue sin irse solo.
            assertEquals(cobro, motivoParaNoCobrarLaMesa(provisional, cheque, "o1", true, false, false, rechazado.copy(intents = 2)))
            assertEquals(CAMBIOS_SIN_SINCRONIZAR, motivoParaNoCobrarLaMesa(provisional, cheque, "o1", true, false, false, enCamino))
        }
    }

    @Test
    fun `la pre-cuenta tampoco promete salir cuando se sincronice un rechazo`() {
        assertEquals(preCuenta, motivoParaNoImprimirPreCuenta(true, cheque, "o1", true, false, rechazado))
        assertEquals(preCuenta, avisoDePreCuentaConCambios(rechazado))
        assertEquals("Esta mesa tiene cambios sin sincronizar: la pre-cuenta sale cuando se sincronicen.", avisoDePreCuentaConCambios(enCamino))
    }

    @Test
    fun `sin internet el saldo en gris dice lo mismo`() {
        val filas = listOf(FilaDeLaOrden("a", "OPEN_TABLE", "PENDING", null), FilaDeLaOrden("x", "UPDATE_DETAILS", "REJECTED", null))
        assertEquals(SaldoSinRed.EnGris(cobro), saldoDeMesaProvisional(emptyMap(), filas))
        assertEquals(SaldoSinRed.EnGris(cobro), saldoDeMesaDelServidor(null, emptyMap(), filas.drop(1), false, true, null, false))
    }

    // Codex r1 #3: el efectivo rechazado no se «marca resuelto»: se revisa como cobro y no se vuelve a cobrar a ciegas.
    @Test
    fun `un cobro en efectivo rechazado manda a revisar el cobro`() {
        val conCobro = TrabajoSinResolver(1, 1, setOf("PAY_CASH"), 4500, cobroRechazado = true)
        assertEquals(MESA_COBRO_POR_REVISAR, motivoParaNoCobrarLaMesa(false, cheque, "o1", true, false, false, conCobro))
        assertEquals(MESA_COBRO_POR_REVISAR, avisoDePreCuentaConCambios(conCobro))
        val filas = listOf(FilaDeLaOrden("p", "PAY_CASH", "REJECTED", 4500))
        assertEquals(SaldoSinRed.EnGris(MESA_COBRO_POR_REVISAR), saldoDeMesaProvisional(emptyMap(), filas))
        assertEquals(SaldoSinRed.EnGris(MESA_COBRO_POR_REVISAR), saldoDeMesaDelServidor(null, emptyMap(), filas, false, true, null, false))
    }
}
