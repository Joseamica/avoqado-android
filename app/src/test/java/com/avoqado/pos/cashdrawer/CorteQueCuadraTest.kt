package com.avoqado.pos.cashdrawer

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository.Desglose
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository.RenglonPorOrigen
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository.TenderRow
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.presentation.CashDrawerViewModel
import com.avoqado.pos.cashdrawer.presentation.llaveDelCorte
import com.avoqado.pos.printing.data.model.PaperWidth
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * hz:80ad6cb1:D1 · «Corte que cuadra con el banco». Con el switch prendido el SERVIDOR manda, además del desglose por método,
 * `porOrigen`: las mismas filas en tres partes (Efectivo · «Lo deposita Avoqado» · «Otras formas de pago»), cada forma de pago con
 * su nombre. El caso real: la terminal cobró $90 con «Pago rápido» y la caja cerró la mesa con «Tarjeta de crédito» $30 a mano:
 * hoy el corte decía «Tarjeta de crédito $120» y el dueño no podía cuadrarlo con su depósito.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CorteQueCuadraTest {
    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())

    private val filas = listOf(
        TenderRow("CASH", 5_000, tipsCents = 300),
        TenderRow("CREDIT_CARD", 12_000, tipsCents = 1_500),
        TenderRow("OTHER", 800),
    )
    private val partes = listOf(
        RenglonPorOrigen("EFECTIVO", "Efectivo", "CASH", 5_000, 300),
        RenglonPorOrigen("AVOQADO", "Tarjeta de crédito", "CREDIT_CARD", 9_000, 1_500),
        RenglonPorOrigen("OTRAS", "Tarjeta de crédito", "CREDIT_CARD", 3_000),
        RenglonPorOrigen("OTRAS", "Uber Eats", "OTHER", 800),
    )

    // MARK: - Lo que llega del SERVIDOR

    private fun cuerpo(porOrigen: String?, extra: String = "") =
        """{"success":true,"data":{"tenderBreakdown":[""" +
            """{"method":"CASH","total":50.00,"tips":3.00},{"method":"CREDIT_CARD","total":120.00,"tips":15.00},""" +
            """{"method":"OTHER","total":8.00,"tips":0}]""" +
            (porOrigen?.let { ""","porOrigen":$it""" } ?: "") + extra + "}}"

    private val porOrigenBueno = """[
        {"seccion":"EFECTIVO","etiqueta":"Efectivo","method":"CASH","total":50.00,"tips":3.00},
        {"seccion":"AVOQADO","etiqueta":"Tarjeta de crédito","method":"CREDIT_CARD","total":90.00,"tips":15.00},
        {"seccion":"OTRAS","etiqueta":"Tarjeta de crédito","method":"CREDIT_CARD","total":30.00,"tips":0},
        {"seccion":"OTRAS","etiqueta":"Uber Eats","method":"OTHER","total":8.00,"tips":0}]"""

    private suspend fun leer(porOrigen: String?, extra: String = "") = cashDrawerRepo(
        dao = FakeCashDrawerDao(),
        client = cashDrawerClient("/cash-drawer/tender-breakdown" to cuerpo(porOrigen, extra)),
    ).getTenderBreakdown(haceMinutos(60), haceMinutos(0))

    @Test fun `P1 r8 #1 prendido sin partes llega marcado, y sólo con un true de JSON`() = runTest {
        assertTrue((leer(null, ""","corteQueCuadra":true""") as Desglose).prendido)
        for (malo in listOf(""","corteQueCuadra":"true"""", ""","corteQueCuadra":1""", ""","corteQueCuadra":false""", "")) {
            assertFalse("se tomó por prendido: $malo", (leer(null, malo) as Desglose).prendido)
        }
    }

    @Test fun `P1 con porOrigen el desglose trae sus tres partes pegadas a sus filas`() = runTest {
        val d = leer(porOrigenBueno) as Desglose
        assertEquals(filas, d.filas)
        assertEquals(partes, d.porOrigen)
    }

    @Test fun `P1 sin porOrigen (switch apagado o SERVIDOR viejo) el desglose es el de hoy`() = runTest {
        val d = leer(null)
        assertEquals(filas, d)
        assertNull(CorteTicketBuilder.partesDelCorte(d))
    }

    @Test fun `P1 un porOrigen ilegible se ignora y el desglose sigue bueno`() = runTest {
        for (malo in listOf("""[{"seccion":"AVOQADO","method":"CREDIT_CARD","total":90}]""", "\"x\"", """[1]""", "null")) {
            val d = leer(malo)
            assertEquals("el desglose de arriba se perdió con $malo", filas, d)
            assertNull("se enseñaron partes ilegibles: $malo", (d as Desglose).porOrigen)
        }
    }

    @Test fun `P1 r7 #8 un campo de otro tipo descarta todas las partes (nunca se adivina un 0)`() = runTest {
        val uber = """{"seccion":"OTRAS","etiqueta":"Uber Eats","method":"OTHER","total":8.00,"tips":0}"""
        for (malo in listOf(
            """{"seccion":"OTRAS","etiqueta":"Uber Eats","method":"OTHER","total":8.00,"tips":"sin dato"}""",
            """{"seccion":"OTRAS","etiqueta":"Uber Eats","method":"OTHER","total":"8.00","tips":0}""",
            """{"seccion":3,"etiqueta":"Uber Eats","method":"OTHER","total":8.00,"tips":0}""",
            """{"seccion":"OTRAS","etiqueta":"Uber Eats","method":"OTHER","total":8.00}""",
        )) {
            assertTrue(porOrigenBueno.contains(uber))
            val d = leer(porOrigenBueno.replace(uber, malo)) as Desglose
            assertEquals(filas, d.filas)
            assertNull("se aceptó $malo", d.porOrigen)
        }
    }

    @Test fun `P1 unas partes que no suman lo mismo que su método no se enseñan`() = runTest {
        val noCuadra = porOrigenBueno.replace(""""total":30.00""", """"total":31.00""")
        assertNull((leer(noCuadra) as Desglose).porOrigen)
    }

    @Test fun `el desglose es igual a una lista con sus filas y distinto si cambian sus partes`() {
        assertEquals(filas, Desglose(filas, partes))
        assertEquals(Desglose(filas, partes), Desglose(filas, partes))
        assertFalse(Desglose(filas, partes) == Desglose(filas, null))
    }

    // MARK: - El papel

    private val cerrada = CashDrawerSessionEntity(
        id = "s1", venueId = "v1", deviceName = "Caja 1", openedByStaffId = "st1", openedByName = "Ana",
        openedAt = 1_785_000_000_000L, startingAmountCents = 50_000, closedAt = 1_785_010_000_000L, actualAmountCents = 55_000,
    )
    private val abierta = cerrada.copy(closedAt = null, actualAmountCents = null, status = "OPEN")
    private val venta = CashDrawerEventEntity(
        id = "e1", sessionId = "s1", venueId = "v1", type = CashDrawerEventType.CASH_SALE.name, amountCents = 5_000, note = null,
        staffId = "st1", staffName = "Ana", createdAt = 1_785_005_000_000L,
    )

    private fun bytes(
        tenders: List<TenderRow>?, session: CashDrawerSessionEntity = cerrada, showExpected: Boolean = true,
        ancho: PaperWidth = PaperWidth.MM80,
    ) = CorteTicketBuilder.build(
        session = session, events = listOf(venta), tenders = tenders, venueName = "Un negocio", paperWidth = ancho,
        isPartial = session.closedAt == null, showExpected = showExpected,
    )

    private fun papel(
        tenders: List<TenderRow>?, session: CashDrawerSessionEntity = cerrada, showExpected: Boolean = true,
        ancho: PaperWidth = PaperWidth.MM80,
    ) = String(bytes(tenders, session, showExpected, ancho), Charsets.ISO_8859_1)

    /** Los importes del renglón [etiqueta] (una expresión regular), en el orden del papel: «Uber Eats      $8.00» → «$8.00». */
    private fun valores(papel: String, etiqueta: String) =
        Regex("$etiqueta {2,}(\\S+)").findAll(papel).map { it.groupValues[1] }.toList()

    private val tarjeta = "Tarjeta de cr.dito"

    @Test fun `P1 el ticket sale en tres partes con cada forma de pago por su nombre`() {
        val p = papel(Desglose(filas, partes))
        val orden = listOf("Efectivo", CorteTicketBuilder.LO_DEPOSITA_AVOQADO, CorteTicketBuilder.ANTES_DE_COMISIONES,
            "Tarjeta de cr", CorteTicketBuilder.OTRAS_FORMAS_DE_PAGO, "Uber Eats").map { p.indexOf(it) }
        assertTrue("faltan o van fuera de orden: $orden", orden.all { it >= 0 } && orden == orden.sorted())
        assertEquals(listOf("\$90.00", "\$30.00"), valores(p, tarjeta))
        assertEquals(listOf("\$8.00"), valores(p, "Uber Eats"))
        assertFalse("«Otros» no es un nombre", p.contains("Otros"))
        // Propinas, una por parte.
        assertEquals(listOf("\$50.00", "\$3.00"), valores(p, "Efectivo"))
        assertEquals(listOf("\$15.00"), valores(p, CorteTicketBuilder.LO_DEPOSITA_AVOQADO))
        assertEquals(listOf("\$18.00"), valores(p, "Total propinas"))
    }

    @Test fun `P1 sin partes el ticket sale byte por byte como hoy`() {
        assertArrayEquals(bytes(filas), bytes(Desglose(filas, null)))
        assertArrayEquals(bytes(filas, abierta), bytes(Desglose(filas, null), abierta))
        assertArrayEquals(bytes(filas, abierta, showExpected = false), bytes(Desglose(filas, null), abierta, showExpected = false))
        assertFalse(papel(filas).contains(CorteTicketBuilder.LO_DEPOSITA_AVOQADO))
    }

    @Test fun `P1 conteo ciego - con las tres partes no se ve nada de lo que hoy se oculta`() {
        val p = papel(Desglose(filas, partes), abierta, showExpected = false)
        assertEquals("el efectivo y su propina se veían", listOf("--", "--"), valores(p, "Efectivo"))
        assertEquals("Uber (o un vale que entra al cajón) se veía", listOf("--"), valores(p, "Uber Eats"))
        assertEquals("la tarjeta sí se ve, como hoy", listOf("\$90.00", "\$30.00"), valores(p, tarjeta))
        assertEquals("la propina de la terminal sí se ve", listOf("\$15.00"), valores(p, CorteTicketBuilder.LO_DEPOSITA_AVOQADO))
        assertEquals(listOf("--"), valores(p, "Total propinas"))
        assertFalse("la propina del cajón se veía", p.contains("estan en el cajon"))
    }

    @Test fun `P1 r8 #1 prendido pero por método (la base tardó), el conteo ciego sigue sin enseñar la propina del cajón`() {
        val p = papel(Desglose(filas, null, prendido = true), abierta, showExpected = false)
        assertEquals("el efectivo y su propina se veían", listOf("--", "--"), valores(p, "Efectivo"))
        assertEquals(listOf("--"), valores(p, "Total propinas"))
        assertFalse("la propina del cajón se veía", p.contains("estan en el cajon"))
        // La de la tarjeta se ve, como hoy.
        assertEquals(listOf("\$120.00", "\$15.00"), valores(p, tarjeta))
        // Apagado (o un SERVIDOR viejo), el conteo ciego es el de hoy, byte por byte.
        assertArrayEquals(bytes(filas, abierta, showExpected = false), bytes(Desglose(filas, null), abierta, showExpected = false))
        // Y sin conteo ciego, prendido por método sale igual que hoy.
        assertArrayEquals(bytes(filas, abierta), bytes(Desglose(filas, null, prendido = true), abierta))
    }

    @Test fun `P1 r7 #9 una propina y su devolución en la misma parte no borran «Propinas»`() {
        val f = listOf(TenderRow("CREDIT_CARD", 9_000, tipsCents = 1_500), TenderRow("OTHER", 2_000, tipsCents = -1_500))
        val d = Desglose(f, listOf(
            RenglonPorOrigen("AVOQADO", "Tarjeta de crédito", "CREDIT_CARD", 9_000, 1_500),
            RenglonPorOrigen("AVOQADO", "Liga de pago", "OTHER", 2_000, -1_500),
        ))
        assertEquals(
            listOf(CorteTicketBuilder.PropinaDelCorte(CorteTicketBuilder.LO_DEPOSITA_AVOQADO, 0)),
            CorteTicketBuilder.propinasDelCorte(d, CorteTicketBuilder.partesDelCorte(d), ciego = false),
        )
        assertTrue(papel(d).contains("PROPINAS"))
    }

    @Test fun `P1 r7 #10 dos nombres largos se parten en renglones y no salen iguales en 58 mm`() {
        val f = listOf(TenderRow("OTHER", 800))
        val d = Desglose(f, listOf(
            RenglonPorOrigen("OTRAS", "Vale de despensa Sucursal Centro", "OTHER", 400),
            RenglonPorOrigen("OTRAS", "Vale de despensa Sucursal Norte", "OTHER", 400),
        ))
        val p = papel(d, ancho = PaperWidth.MM58)
        assertTrue("se recortó: $p", p.contains("Centro") && p.contains("Norte"))
        assertEquals(2, Regex("\\$4\\.00").findAll(p).count())
        // Los renglones de los vales caben en el papel (los demás llevan códigos de impresora que no se ven).
        val vales = p.lines().filter { l -> listOf("Vale", "Centro", "Norte").any { it in l } }
        assertTrue(vales.joinToString("|"), vales.size >= 4 && vales.all { it.length <= PaperWidth.MM58.charsPerLine })
    }

    // MARK: - La pantalla recibe las partes de SU lectura

    @Test fun `P1 la pantalla recibe las partes de la lectura y se entera si la siguiente ya no las trae`() {
        val repo = mockk<CashDrawerRepository>(relaxed = true)
        var lectura = 0
        coEvery { repo.getTenderBreakdown(10L, 20L, any()) } answers { if (++lectura == 1) Desglose(filas, partes) else Desglose(filas) }
        val vm = CashDrawerViewModel(
            repository = repo, printerService = mockk(relaxed = true), roleManager = mockk(relaxed = true),
            tpvSettingsRepository = mockk(relaxed = true), conectividad = mockk(relaxed = true),
            permissionOverrideRepository = mockk(relaxed = true), comprobantes = mockk(relaxed = true),
            secureStorage = mockk(relaxed = true),
        )
        val llave = llaveDelCorte(cerrada.copy(openedAt = 10L, closedAt = 20L))
        vm.loadTenderBreakdown(llave, 10L, 20L)
        assertNotNull(CorteTicketBuilder.partesDelCorte(vm.desgloses.value[llave]?.filas))
        vm.loadTenderBreakdown(llave, 10L, 20L) // el switch se apagó entre las dos lecturas
        assertNull(CorteTicketBuilder.partesDelCorte(vm.desgloses.value[llave]?.filas))
    }
}
