package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.CuentaDelCierre
import com.avoqado.pos.cashdrawer.data.PreferenciasDelCierre
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cierre de caja con «Fondo para mañana» (hz:38821b26:D6): la cuenta, los textos y la nota. */
class CierreConFondoTest {

    private val alcanza = CuentaDelCierre(350_050, 100_000)
    private val noAlcanza = CuentaDelCierre(85_025, 100_000)

    @Test
    fun `alcanza y dice cuanto retirar`() {
        assertEquals(250_050, alcanza.retiroCents)
        assertEquals(100_000, alcanza.quedaCents)
        assertEquals(0, alcanza.faltaCents)
        assertTrue(alcanza.alcanza)
        assertEquals(
            "Vas a retirar \$2,500.50 y dejar \$1,000.00 en el cajón.",
            CierreConFondo.textoAntesDeCerrar(alcanza),
        )
    }

    @Test
    fun `no alcanza y no retira nada`() {
        assertEquals(0, noAlcanza.retiroCents)
        assertEquals(85_025, noAlcanza.quedaCents)
        assertEquals(14_975, noAlcanza.faltaCents)
        assertEquals(
            "No alcanza para dejar \$1,000.00 de fondo: faltan \$149.75. No retires nada.",
            CierreConFondo.textoAntesDeCerrar(noAlcanza),
        )
    }

    @Test
    fun `despues de cerrar segun el permiso`() {
        assertEquals(
            "Retira \$2,500.50 del cajón y guárdalo. Quedan \$1,000.00 de fondo para mañana.",
            CierreConFondo.textoDespuesDeCerrar(alcanza, puedeRetirar = true),
        )
        assertEquals(
            "Entrega \$2,500.50 al gerente. Quedan \$1,000.00 de fondo para mañana.",
            CierreConFondo.textoDespuesDeCerrar(alcanza, puedeRetirar = false),
        )
        val esperado = "No retires nada: faltan \$149.75 para el fondo de \$1,000.00. Quedan \$850.25 en el cajón."
        assertEquals(esperado, CierreConFondo.textoDespuesDeCerrar(noAlcanza, puedeRetirar = true))
        assertEquals(esperado, CierreConFondo.textoDespuesDeCerrar(noAlcanza, puedeRetirar = false))
    }

    @Test
    fun `recordatorio de apertura`() {
        assertEquals(
            "Al cerrar, este aparato calculó dejar \$1,000.00 en el cajón. Cuenta y escribe lo que hay.",
            CierreConFondo.recordatorioDeApertura(100_000),
        )
    }

    @Test
    fun `nota ida y vuelta`() {
        val sola = CierreConFondo.notaDelCierre(null, alcanza)
        assertEquals("Contó \$3,500.50 · Fondo para mañana: \$1,000.00 · Para retirar: \$2,500.50", sola)
        val conNota = CierreConFondo.notaDelCierre("faltó cambio · \$20", alcanza)
        assertTrue(conNota.startsWith("faltó cambio · \$20 · Contó "))
        assertEquals(alcanza, CierreConFondo.cuentaDeLaNota(sola))
        assertEquals(alcanza, CierreConFondo.cuentaDeLaNota(conNota))
        assertEquals(noAlcanza, CierreConFondo.cuentaDeLaNota(CierreConFondo.notaDelCierre(null, noAlcanza)))
    }

    @Test
    fun `nota que no es del cierre no cuenta`() {
        assertNull(CierreConFondo.cuentaDeLaNota("cerrado sin fondo"))
        assertNull(CierreConFondo.cuentaDeLaNota(null))
        assertNull(CierreConFondo.cuentaDeLaNota("Fondo para mañana: \$100.00, ya se lo llevó el gerente"))
        assertNull(CierreConFondo.cuentaDeLaNota("Ya se retiró · Fondo para mañana: \$1,000.00 · Para retirar: \$500.00"))
        assertNull(
            CierreConFondo.cuentaDeLaNota(
                "Contó \$3,500.50 · Fondo para mañana: \$1,000.00 · Para retirar: \$2,500.50 y algo más",
            ),
        )
        assertNull(
            CierreConFondo.cuentaDeLaNota("Contó \$3,500.50 · Fondo para mañana: \$1,000.00 · Para retirar: \$9.00"),
        )
    }

    @Test
    fun `preferencias ida y vuelta y json roto`() {
        val p = PreferenciasDelCierre(true, 100_000, 85_025)
        assertEquals(p, PreferenciasDelCierre.fromJson(p.toJson()))
        assertEquals(PreferenciasDelCierre(), PreferenciasDelCierre.fromJson("{basura"))
        assertEquals(PreferenciasDelCierre(), PreferenciasDelCierre.fromJson(null))
        assertEquals("cierreConFondo.v-1", CierreConFondo.llaveDelCierre("v-1"))
    }
}
