package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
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
    fun `el boton de cerrar con interruptor y fondo`() {
        assertEquals("prendido y fondo vacío o inválido", false, CierreConFondo.puedeCerrar(350_050, true, null, false))
        assertEquals("prendido y fondo en cero", true, CierreConFondo.puedeCerrar(350_050, true, 0, false))
        assertEquals("apagado, como hoy", true, CierreConFondo.puedeCerrar(350_050, false, null, false))
        assertEquals("sin conteo", false, CierreConFondo.puedeCerrar(null, false, null, false))
        assertEquals("cerrando", false, CierreConFondo.puedeCerrar(350_050, true, 100_000, true))
    }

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

    @Test
    fun `contado igual al fondo no retira nada`() {
        val c = CuentaDelCierre(100_000, 100_000)
        assertEquals("No hay nada que retirar: dejas \$1,000.00 en el cajón.", CierreConFondo.textoAntesDeCerrar(c))
        val despues = "No hay nada que retirar. Quedan \$1,000.00 de fondo para mañana."
        assertEquals(despues, CierreConFondo.textoDespuesDeCerrar(c, puedeRetirar = true))
        assertEquals(despues, CierreConFondo.textoDespuesDeCerrar(c, puedeRetirar = false))
        assertEquals(c, CierreConFondo.cuentaDeLaNota(CierreConFondo.notaDelCierre(null, c)))
    }

    @Test
    fun `importe de un millon o mas ida y vuelta`() {
        val c = CuentaDelCierre(123_456_789, 100_000)
        val nota = CierreConFondo.notaDelCierre(null, c)
        assertTrue(nota, nota.startsWith("Contó \$1,234,567.89 · "))
        assertEquals(c, CierreConFondo.cuentaDeLaNota(nota))
    }

    @Test
    fun `nota tecleada con una frase valida gana la ultima`() {
        val vieja = CierreConFondo.notaDelCierre(null, noAlcanza)
        assertEquals(alcanza, CierreConFondo.cuentaDeLaNota(CierreConFondo.notaDelCierre(vieja, alcanza)))
    }

    @Test
    fun `la frase pegada a otro texto o con salto final no cuenta`() {
        val frase = "Contó \$3,500.50 · Fondo para mañana: \$1,000.00 · Para retirar: \$2,500.50"
        assertNull(CierreConFondo.cuentaDeLaNota("x$frase"))
        assertNull(CierreConFondo.cuentaDeLaNota(frase + "\n"))
        assertEquals(alcanza, CierreConFondo.cuentaDeLaNota(frase))
    }

    @Test
    fun `recuadro con conteo guardado da la orden`() {
        assertEquals(
            CierreConFondo.textoDespuesDeCerrar(alcanza, true),
            CierreConFondo.textoDelRecuadro(alcanza, true, null),
        )
    }

    @Test
    fun `recuadro de quien no puede retirar manda entregar al gerente`() {
        assertEquals(
            "Entrega \$2,500.50 al gerente. Quedan \$1,000.00 de fondo para mañana.",
            CierreConFondo.textoDelRecuadro(alcanza, false, null),
        )
    }

    @Test
    fun `recuadro de caja que cerro otro aparato no da orden`() {
        val texto = CierreConFondo.textoDelRecuadro(alcanza, true, CorteTicketBuilder.conteoNoGuardado(seCerroSola = false))
        assertEquals("No retires nada: esta caja ya la había cerrado otro aparato.", texto)
    }

    @Test
    fun `recuadro de caja que se cerro sola no da orden`() {
        val texto = CierreConFondo.textoDelRecuadro(alcanza, true, CorteTicketBuilder.conteoNoGuardado(seCerroSola = true))
        assertEquals("No retires nada: esta caja ya se había cerrado sola.", texto)
    }
}
