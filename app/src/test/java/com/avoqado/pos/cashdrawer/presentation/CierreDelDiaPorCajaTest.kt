package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.cashdrawer.data.EndOfDayResponse
import com.avoqado.pos.cashdrawer.data.EndOfDaySummary
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Varias cajas (hz:de3ca3e4:D1, Task 17, decisión 15): el «Cierre del día» por caja, leído de la respuesta REAL del SERVIDOR
 * (`end-of-day.mobile.service.ts`, Task 8): `porCaja`, `porCajaTotal`, `sinCajaCents`, `listoParaCerrar` y `openDrawers[].cajaNombre`.
 */
class CierreDelDiaPorCajaTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private fun leer(data: String): EndOfDaySummary =
        json.decodeFromString(EndOfDayResponse.serializer(), """{"success":true,"data":$data}""").data!!

    /** La principal cerrada con −$10, Barra abierta, $90 sin caja; nada más pendiente (por eso `readyToClose` es false y `listo…` true). */
    private val nuevo = """
        {"from":"2026-12-04T10:00:00.000Z","to":"2026-12-05T10:00:00.000Z",
         "sales":{"totalCents":900000,"tipsCents":0,"transactionCount":12,"averageTicketCents":75000,"tenders":[]},
         "openChecks":{"count":0,"totalCents":0},
         "openDrawers":[{"id":"s2","openedByName":"Ana Ruiz","openedAt":"2026-12-04T18:00:00.000Z","startingAmountCents":50000,"cajaNombre":"Barra"}],
         "clockedInStaff":[],
         "readyToClose":false,
         "listoParaCerrar":true,
         "porCaja":[
           {"cajaId":null,"nombre":"Caja principal","abierta":false,"debeHaberCents":421000,"contadoCents":420000,"diferenciaCents":-1000,"enCursoCents":null},
           {"cajaId":"ckbarra0000000000000000001","nombre":"Barra","abierta":true,"debeHaberCents":185000,"contadoCents":null,"diferenciaCents":null,"enCursoCents":185000}
         ],
         "porCajaTotal":{"debeHaberCents":615000,"contadoCents":420000,"diferenciaCents":-1000},
         "sinCajaCents":9000}
    """.trimIndent()

    /** El mismo día, sin `cash-drawer:view-expected`: el SERVIDOR manda «debe haber» y «diferencia» en null. */
    private val ciego = nuevo
        .replace(""""debeHaberCents":421000""", """"debeHaberCents":null""")
        .replace(""""diferenciaCents":-1000,"enCursoCents":null""", """"diferenciaCents":null,"enCursoCents":null""")
        .replace(""""debeHaberCents":185000""", """"debeHaberCents":null""")
        .replace(""""enCursoCents":185000""", """"enCursoCents":null""")
        .replace(""""porCajaTotal":{"debeHaberCents":615000,"contadoCents":420000,"diferenciaCents":-1000}""",
            """"porCajaTotal":{"debeHaberCents":null,"contadoCents":420000,"diferenciaCents":null}""")

    /** Un SERVIDOR de antes de varias cajas. */
    private val viejo = """
        {"from":"2026-12-04T10:00:00.000Z","to":"2026-12-05T10:00:00.000Z",
         "openChecks":{"count":0,"totalCents":0},
         "openDrawers":[{"id":"s1","openedByName":"Ana Ruiz","openedAt":"2026-12-04T15:00:00.000Z","startingAmountCents":50000}],
         "clockedInStaff":[],"readyToClose":false}
    """.trimIndent()

    @Test
    fun `P1 cierre del dia por caja - tabla con Sin caja y Total`() {
        assertEquals(
            listOf(
                FilaDelCierre("Caja principal", "$4,210.00", "$4,200.00", "-$10.00"),
                FilaDelCierre("Barra (abierta)", "$1,850.00", "—", "—"),
                FilaDelCierre("Sin caja", "$90.00", "—", "—"),
                FilaDelCierre("Total", "$6,150.00", "$4,200.00", "-$10.00", esTotal = true),
            ),
            CierreDelDiaPorCaja.tabla(leer(nuevo), puedeVerEsperado = true),
        )
    }

    @Test
    fun `P1 con Barra abierta y nada mas pendiente - Todo listo y el aviso amarillo que lleva a Caja`() {
        val s = leer(nuevo)
        assertFalse("las apps viejas siguen viendo que frena", s.readyToClose)
        assertTrue("el letrero usa listoParaCerrar", CierreDelDiaPorCaja.listoParaCerrar(s))
        assertEquals("1 caja sin cerrar · Barra · Ir a Caja", CierreDelDiaPorCaja.avisoDeCajasSinCerrar(s))
    }

    @Test
    fun `dos cajas abiertas se nombran juntas`() {
        val s = leer(nuevo.replace(""""abierta":false""", """"abierta":true"""))
        assertEquals("2 cajas sin cerrar · Caja principal, Barra · Ir a Caja", CierreDelDiaPorCaja.avisoDeCajasSinCerrar(s))
    }

    @Test
    fun `P1 conteo ciego - Debe haber y Diferencia se revelan al cerrar la caja`() {
        val r = CierreDelDiaPorCaja.SE_REVELA
        assertEquals("Se revela al cerrar la caja", r)
        assertEquals(
            listOf(
                FilaDelCierre("Caja principal", r, "$4,200.00", r),
                FilaDelCierre("Barra (abierta)", r, "—", r),
                FilaDelCierre("Sin caja", "$90.00", "—", "—"),
                FilaDelCierre("Total", r, "$4,200.00", r, esTotal = true),
            ),
            // Aunque el SERVIDOR mandara el esperado, sin el permiso la app tampoco lo enseña.
            CierreDelDiaPorCaja.tabla(leer(ciego), puedeVerEsperado = false),
        )
        assertEquals(CierreDelDiaPorCaja.tabla(leer(ciego), false), CierreDelDiaPorCaja.tabla(leer(nuevo), false))
    }

    @Test
    fun `P1 con un SERVIDOR viejo se pinta lo de hoy`() {
        val s = leer(viejo)
        assertNull("sin tabla", CierreDelDiaPorCaja.tabla(s, puedeVerEsperado = true))
        assertNull("sin aviso nuevo: sigue el renglón que frena", CierreDelDiaPorCaja.avisoDeCajasSinCerrar(s))
        assertFalse(CierreDelDiaPorCaja.hablaDeCajas(s))
        assertFalse("el letrero sigue con readyToClose", CierreDelDiaPorCaja.listoParaCerrar(s))
        assertNull(s.openDrawers.single().cajaNombre)
    }

    /**
     * hz:e442c30d:D2: un cobro en efectivo llegó después de firmar el corte de la principal. El SERVIDOR lo suma al «Debe haber» del
     * Total y lo manda en `llegoDespuesCents` de su caja; sin su renglón, la caja dice $600 y el Total $650 con una sola caja.
     */
    private val conLlegoDespues = """
        {"from":"2026-12-10T10:00:00.000Z","to":"2026-12-11T10:00:00.000Z",
         "openChecks":{"count":0,"totalCents":0},"openDrawers":[],"clockedInStaff":[],"readyToClose":true,"listoParaCerrar":true,
         "porCaja":[{"cajaId":null,"nombre":"Caja principal","abierta":false,"debeHaberCents":60000,"contadoCents":65000,"diferenciaCents":5000,"enCursoCents":null,"llegoDespuesCents":5000}],
         "porCajaTotal":{"debeHaberCents":65000,"contadoCents":65000,"diferenciaCents":5000},
         "sinCajaCents":0}
    """.trimIndent()

    @Test
    fun `D2 lo que llego despues del corte va en su renglon bajo su caja y la columna Debe haber cuadra con el Total`() {
        val filas = CierreDelDiaPorCaja.tabla(leer(conLlegoDespues), puedeVerEsperado = true)!!
        assertEquals(
            listOf(
                FilaDelCierre("Caja principal", "$600.00", "$650.00", "$50.00"),
                FilaDelCierre("Llegó después del corte", "+$50.00", "—", "—", esDetalle = true),
                FilaDelCierre("Total", "$650.00", "$650.00", "$50.00", esTotal = true),
            ),
            filas,
        )
        // Lo que llegó después también puede restar (un retiro o una devolución en efectivo).
        val resta = CierreDelDiaPorCaja.tabla(leer(conLlegoDespues.replace(""""llegoDespuesCents":5000""", """"llegoDespuesCents":-2000""")), true)!!
        assertEquals("-$20.00", resta[1].debeHaber)
    }

    @Test
    fun `D2 conteo ciego o sin nada que llego despues no hay renglon`() {
        val ciego = conLlegoDespues.replace(""""llegoDespuesCents":5000""", """"llegoDespuesCents":null""")
        assertEquals(2, CierreDelDiaPorCaja.tabla(leer(ciego), puedeVerEsperado = false)!!.size)
        // Aunque el SERVIDOR lo mandara, sin el permiso no se enseña (revelaría el esperado).
        assertEquals(2, CierreDelDiaPorCaja.tabla(leer(conLlegoDespues), puedeVerEsperado = false)!!.size)
        val cero = conLlegoDespues.replace(""","llegoDespuesCents":5000""", "")
        assertEquals(2, CierreDelDiaPorCaja.tabla(leer(cero), puedeVerEsperado = true)!!.size)
    }

    @Test
    fun `sin efectivo sin caja no hay fila Sin caja`() {
        val s = leer(nuevo.replace(""""sinCajaCents":9000""", """"sinCajaCents":0"""))
        assertFalse(CierreDelDiaPorCaja.tabla(s, true)!!.any { it.caja == "Sin caja" })
    }

    @Test
    fun `un dia sin cajas ni efectivo sin caja no tiene tabla`() {
        val s = leer(nuevo.replace(Regex(""""porCaja":\[.*?\],""", RegexOption.DOT_MATCHES_ALL), """"porCaja":[],""")
            .replace(""""sinCajaCents":9000""", """"sinCajaCents":0"""))
        assertEquals(emptyList<FilaDelCierre>(), CierreDelDiaPorCaja.tabla(s, true))
        assertNull(CierreDelDiaPorCaja.avisoDeCajasSinCerrar(s))
    }

    @Test
    fun `el encabezado dice desde que hora cuenta el SERVIDOR y que son todos los aparatos`() {
        assertEquals("Desde las 4:00 · todos los aparatos", CierreDelDiaPorCaja.encabezado("2026-12-04T10:00:00.000Z", "America/Mexico_City"))
        // Un SERVIDOR que todavía corta a medianoche: la hora real.
        assertEquals("Desde las 0:00 · todos los aparatos", CierreDelDiaPorCaja.encabezado("2026-12-05T06:00:00.000Z", "America/Mexico_City"))
        // Sin dato: la hora de corte del día de negocio.
        assertEquals("Desde las 4:00 · todos los aparatos", CierreDelDiaPorCaja.encabezado("", "America/Mexico_City"))
    }

    @Test
    fun `sin red se pinta la caja de este aparato con lo local`() {
        assertEquals(
            listOf(FilaDelCierre("Caja principal (abierta)", "$500.00", "—", "—")),
            CierreDelDiaPorCaja.tablaLocal(CierreLocal("Caja principal", 50_000)),
        )
        assertEquals(
            listOf(FilaDelCierre("Caja principal (abierta)", CierreDelDiaPorCaja.SE_REVELA, "—", "—")),
            CierreDelDiaPorCaja.tablaLocal(CierreLocal("Caja principal", debeHaberCents = null)),
        )
        assertTrue(CierreDelDiaPorCaja.AVISO_SIN_RED.startsWith("Sin conexión"))
    }
}
