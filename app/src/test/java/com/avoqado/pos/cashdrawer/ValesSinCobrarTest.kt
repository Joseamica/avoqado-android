package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.EndOfDayResponse
import com.avoqado.pos.cashdrawer.data.EndOfDaySummary
import com.avoqado.pos.cashdrawer.data.UnpaidAreaTicket
import com.avoqado.pos.cashdrawer.data.UnpaidAreaTickets
import com.avoqado.pos.cashdrawer.data.ValesSinCobrar
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * «Vales sin cobrar» en el Cierre del día (hz:ddfcd1d0:D2).
 *
 * Un mostrador emite el vale y el cliente lo paga en la caja. Un vale emitido que nadie cobró y cuyo producto ya no está en
 * el área es dinero que no llegó a la caja: el gerente necesita la lista al cerrar para ir a preguntar. Aquí se fija lo que
 * LEE en pantalla (el cuarto renglón de «Antes de cerrar») y cuándo esa lista puede ir en el papel de un corte.
 */
class ValesSinCobrarTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun vale(
        code: String = "9100000017",
        area: String = "Cremería",
        cents: Int = 18_550,
        // 15:04 UTC = 09:04 en la zona por defecto de las pruebas (America/Mexico_City).
        issuedAt: String = "2026-12-01T15:04:00.000Z",
        quien: String? = "Rosa Pérez",
        aparato: String? = "PC Cremería",
        status: String = "ISSUED",
    ) = UnpaidAreaTicket(code, area, cents, issuedAt, quien, aparato, status)

    private fun vales(vararg v: UnpaidAreaTicket, count: Int = v.size, totalCents: Int = v.sumOf { it.totalCents }) =
        UnpaidAreaTickets(count = count, totalCents = totalCents, tickets = v.toList())

    // MARK: - Lo que manda el servidor

    @Test
    fun `P1 un servidor o un negocio sin vales no manda el campo y el resumen se lee igual que siempre`() {
        val cuerpo = """{"success":true,"data":{"from":"a","to":"b","readyToClose":true,"openChecks":{"count":0,"totalCents":0}}}"""
        val s = json.decodeFromString(EndOfDayResponse.serializer(), cuerpo).data!!
        assertNull("sin el campo no hay renglón de vales", s.unpaidAreaTickets)
        assertTrue(s.readyToClose)
    }

    /** El servidor omite el campo cuando el negocio no usa vales y también cuando su lectura falló: en los dos casos no hay renglón. */
    @Test
    fun `P1 el campo ausente y el campo en null se leen igual, sin renglon de vales`() {
        val ausente = """{"success":true,"data":{"readyToClose":true}}"""
        val enNull = """{"success":true,"data":{"readyToClose":true,"unpaidAreaTickets":null}}"""
        assertNull(json.decodeFromString(EndOfDayResponse.serializer(), ausente).data!!.unpaidAreaTickets)
        assertNull(json.decodeFromString(EndOfDayResponse.serializer(), enNull).data!!.unpaidAreaTickets)
    }

    @Test
    fun `se leen la cuenta, la suma y cada vale, y un vale sin empleado ni aparato no truena`() {
        val cuerpo = """
            {"success":true,"data":{"readyToClose":true,"unpaidAreaTickets":{"count":2,"totalCents":22560,"tickets":[
              {"code":"9100000017","areaName":"Cremería","totalCents":18550,"issuedAt":"2026-12-01T15:04:00.000Z",
               "issuedByName":"Rosa Pérez","terminalName":"PC Cremería","status":"ISSUED"},
              {"code":"9100000024","areaName":"Panadería","totalCents":4010,"issuedAt":"2026-12-01T16:30:00.000Z",
               "issuedByName":null,"terminalName":null,"status":"EXPIRED","campoDelFuturo":1}
            ]}}}
        """.trimIndent()
        val v = json.decodeFromString(EndOfDayResponse.serializer(), cuerpo).data!!.unpaidAreaTickets!!
        assertEquals(2, v.count)
        assertEquals(22_560, v.totalCents)
        assertEquals("Rosa Pérez", v.tickets[0].issuedByName)
        assertNull(v.tickets[1].issuedByName)
        assertEquals("EXPIRED", v.tickets[1].status)
    }

    // MARK: - El renglón de «Antes de cerrar»

    @Test
    fun `sin vales pendientes el renglon queda resuelto y sin detalle`() {
        val v = vales()
        assertTrue(ValesSinCobrar.resuelto(v))
        assertEquals("Sin vales por cobrar", ValesSinCobrar.TEXTO_RESUELTO)
        assertNull(ValesSinCobrar.detalle(v))
    }

    @Test
    fun `P1 con vales pendientes dice cuantos y cuanto, en singular y en plural`() {
        assertEquals("1 vale sin cobrar (\$185.50)", ValesSinCobrar.aviso(vales(vale())))
        assertEquals(
            "3 vales sin cobrar (\$410.60)",
            ValesSinCobrar.aviso(vales(vale(), vale(code = "9100000024", cents = 4_010), vale(code = "9100000031", cents = 18_500))),
        )
        assertFalse(ValesSinCobrar.resuelto(vales(vale())))
    }

    @Test
    fun `P1 el detalle dice que hacer y lista area, codigo, total, hora y quien lo emitio`() {
        val d = ValesSinCobrar.detalle(vales(vale(), vale(code = "9100000024", area = "Panadería", cents = 4_010, quien = "Luis")))!!
        val renglones = d.lines()
        assertEquals(ValesSinCobrar.QUE_HACER, renglones[0])
        assertEquals("Cremería · 9100000017 · \$185.50 · 09:04 · Rosa Pérez", renglones[1])
        assertEquals("Panadería · 9100000024 · \$40.10 · 09:04 · Luis", renglones[2])
        assertEquals(3, renglones.size)
    }

    @Test
    fun `sin empleado se nombra el aparato, y sin ninguno de los dos el renglon no inventa a nadie`() {
        assertEquals("Cremería · 9100000017 · \$185.50 · 09:04 · PC Cremería", ValesSinCobrar.renglon(vale(quien = null)))
        assertEquals("Cremería · 9100000017 · \$185.50 · 09:04", ValesSinCobrar.renglon(vale(quien = null, aparato = null)))
        assertEquals("Cremería · 9100000017 · \$185.50 · 09:04", ValesSinCobrar.renglon(vale(quien = " ", aparato = "")))
    }

    @Test
    fun `un vale vencido o que se esta cobrando lo dice, y un estado que no conozco no agrega nada`() {
        assertTrue(ValesSinCobrar.renglon(vale(status = "EXPIRED")).endsWith(" · vencido"))
        // Una caja lo tiene a medio cobro (puede llevar un abono): por ese vale se va a la caja, no al área.
        assertTrue(ValesSinCobrar.renglon(vale(status = "CLAIMED")).endsWith(" · en cobro en caja"))
        assertTrue(ValesSinCobrar.renglon(vale(status = "ALGO_NUEVO")).endsWith("Rosa Pérez"))
    }

    @Test
    fun `P1 si el servidor acoto la lista se dice cuantos faltan, nunca se truncan en silencio`() {
        val d = ValesSinCobrar.detalle(vales(vale(), vale(code = "9100000024"), count = 140, totalCents = 2_100_000))!!
        assertEquals("y 138 más", d.lines().last())
        assertEquals("140 vales sin cobrar (\$21,000.00)", ValesSinCobrar.aviso(vales(vale(), count = 140, totalCents = 2_100_000)))
    }

    @Test
    fun `una hora ilegible deja el renglon sin hora en vez de tronar`() {
        assertEquals("Cremería · 9100000017 · \$185.50 · Rosa Pérez", ValesSinCobrar.renglon(vale(issuedAt = "no-es-fecha")))
    }

    // MARK: - El letrero de arriba

    @Test
    fun `P1 los vales no bloquean el cierre pero el letrero de todo listo los menciona`() {
        assertEquals("No hay cuentas ni cajas abiertas.", ValesSinCobrar.letreroDeListo(null))
        assertEquals("No hay cuentas ni cajas abiertas.", ValesSinCobrar.letreroDeListo(vales()))
        assertEquals(
            "No hay cuentas ni cajas abiertas. Revisa los vales sin cobrar de abajo.",
            ValesSinCobrar.letreroDeListo(vales(vale())),
        )
    }

    // MARK: - Cuándo van en el papel de un corte

    private val hoy = EndOfDaySummary(
        from = "2026-12-01T06:00:00.000Z",
        to = "2026-12-02T05:59:59.999Z",
        unpaidAreaTickets = vales(vale()),
    )
    private fun millis(iso: String) = java.time.Instant.parse(iso).toEpochMilli()

    @Test
    fun `P1 los vales de hoy van en el corte de una caja que cierra hoy`() {
        assertNotNull(hoy.valesParaElCorte(millis("2026-12-01T23:10:00.000Z")))
        assertNotNull(hoy.valesParaElCorte(millis("2026-12-01T06:00:00.000Z")))
        assertNotNull(hoy.valesParaElCorte(millis("2026-12-02T05:59:59.999Z")))
    }

    @Test
    fun `P1 el corte de una caja de otro dia no lleva los vales de hoy`() {
        // Reimprimir el corte de ayer con los vales de HOY sería un papel falso.
        assertNull(hoy.valesParaElCorte(millis("2026-12-01T05:59:59.000Z")))
        assertNull(hoy.valesParaElCorte(millis("2026-11-24T20:00:00.000Z")))
        assertNull(hoy.valesParaElCorte(millis("2026-12-02T06:00:00.000Z")))
    }

    @Test
    fun `los vales del corte viajan con el inicio de su dia, para que el papel imprima esa fecha`() {
        val delDia = hoy.valesParaElCorte(millis("2026-12-01T23:10:00.000Z"))!!
        assertEquals("2026-12-01T06:00:00.000Z", delDia.desde)
        assertEquals(hoy.unpaidAreaTickets, delDia.vales)
        assertEquals("VALES SIN COBRAR (01/12/2026)", ValesSinCobrar.tituloDelTicket(delDia.desde))
    }

    @Test
    fun `sin vales en el resumen o con un dia ilegible no hay nada que imprimir`() {
        assertNull(hoy.copy(unpaidAreaTickets = null).valesParaElCorte(millis("2026-12-01T23:10:00.000Z")))
        assertNull(hoy.copy(from = "", to = "").valesParaElCorte(millis("2026-12-01T23:10:00.000Z")))
    }
}
