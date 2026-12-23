package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.LlegoDespues
import com.avoqado.pos.cashdrawer.data.LlegoDespuesGuardado
import com.avoqado.pos.cashdrawer.data.LoQueLlegoDespues
import com.avoqado.pos.cashdrawer.data.MAPA_DE_LLEGO_DESPUES
import com.avoqado.pos.cashdrawer.data.MovimientoQueLlegoDespues
import com.avoqado.pos.cashdrawer.data.PaginasDeMas
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.printing.data.model.PaperWidth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:de3ca3e4:D1 (plan v12 §5, §9 y B9): el corte firmado por el SERVIDOR no cambia; lo que llega después sale DEBAJO, en
 * «Llegó después», con su total y la diferencia «con lo que llegó después».
 */
class LlegoDespuesTest {

    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    private val cerrada = haceMinutos(60)
    private val cobro = haceMinutos(90)

    /** La sesión cerrada como la manda `GET /history` del SERVIDOR (formatSession, montos en pesos). */
    private fun sesionCerradaJson(
        eventos: String,
        llegoDespues: String = "[]",
        siguiente: String? = null,
        total: String? = "0",
        diferencia: String? = "0",
    ) = """
        {"id":"srv-1","venueId":"venue-1","deviceName":"Sunmi D3","status":"CLOSED",
         "openedByStaffId":"staff-1","openedByName":"Ana Ruiz",
         "openedAt":"${isoDe(haceMinutos(600))}","startingAmount":5000,
         "closedByStaffId":"staff-1","closedByName":"Ana Ruiz","closedAt":"${isoDe(cerrada)}",
         "actualAmount":5280,"expectedAmount":5280,"overShort":0,"closingNote":null,
         "events":[$eventos],
         "llegoDespues":$llegoDespues,
         ${if (siguiente == null) "\"llegoDespuesSiguiente\":null," else "\"llegoDespuesSiguiente\":\"$siguiente\","}
         ${if (total == null) "" else "\"totalLlegoDespues\":$total,"}
         "diferenciaConLoQueLlego":${diferencia ?: "null"}}
    """.trimIndent()

    private fun renglon(tipo: String, monto: String, llave: String?, aparato: String? = "Barra", hora: Long = cobro) =
        """{"tipo":"$tipo","monto":$monto,"hora":"${isoDe(hora)}","horaDeRegistro":"${isoDe(haceMinutos(5))}",""" +
            """"llave":${llave?.let { "\"$it\"" } ?: "null"},"aparato":${aparato?.let { "\"$it\"" } ?: "null"}}"""

    private val eventosDelCorte = listOf(
        eventoJson("srv-open", "OPEN", "5000", createdAt = haceMinutos(600)),
        eventoJson("srv-venta", "CASH_SALE", "280", localId = "srv-cash-sale:p1", createdAt = haceMinutos(300)),
        eventoJson("srv-close", "CLOSE", "5280", createdAt = cerrada),
    ).joinToString(",")

    // MARK: - Lo que manda el SERVIDOR

    @Test
    fun `lee los renglones con signo, la hora del cobro, el total y la diferencia`() {
        val l = LlegoDespues.leer(
            obj(
                sesionCerradaJson(
                    eventosDelCorte,
                    llegoDespues = "[${renglon("CASH_SALE", "80", "srv-cash-sale:p9")},${renglon("PAY_OUT", "-50", "loc-retiro", aparato = null)}]",
                    siguiente = "c1",
                    total = "30",
                    diferencia = "-30",
                ),
            ),
        )!!
        assertEquals(listOf(8_000, -5_000), l.movimientos.map { it.montoCents })
        assertEquals(cobro / 1000, l.movimientos.first().horaDelCobro / 1000)
        assertEquals(3_000, l.totalCents)
        assertEquals(-3_000, l.diferenciaCents)
        assertEquals("c1", l.siguiente)
        assertNull(l.movimientos[1].aparato)
        assertTrue(l.hayAlgo)
        assertEquals(setOf("srv-cash-sale:p9", "loc-retiro"), l.llaves)
    }

    @Test
    fun `un servidor que no manda el bloque no inventa nada`() {
        assertNull(LlegoDespues.leer(obj(sesionCerradaJson(eventosDelCorte, total = null))))
    }

    @Test
    fun `sin nada que llego despues la seccion no sale`() {
        assertFalse(LlegoDespues.leer(obj(sesionCerradaJson(eventosDelCorte)))!!.hayAlgo)
    }

    @Test
    fun `la diferencia nula no se pinta y la cero dice sin diferencia`() {
        assertNull(LlegoDespues.lineaDeDiferencia(null))
        assertEquals("Con lo que llegó después: sobrante $20.00", LlegoDespues.lineaDeDiferencia(2_000))
        assertEquals("Con lo que llegó después: faltante $20.00", LlegoDespues.lineaDeDiferencia(-2_000))
        assertEquals("Con lo que llegó después: sin diferencia", LlegoDespues.lineaDeDiferencia(0))
    }

    @Test
    fun `el aparato que no se sabe dice Aparato no disponible y la devolucion se nombra`() {
        val m = MovimientoQueLlegoDespues("PAY_OUT", -5_000, cobro, llave = "srv-refund:r1", aparato = null)
        assertTrue(LlegoDespues.detalle(m, cerrada).endsWith(LlegoDespues.APARATO_NO_DISPONIBLE))
        assertEquals("Reembolso en efectivo", LlegoDespues.etiquetaDelTipo(m))
        assertEquals("Retiro de efectivo", LlegoDespues.etiquetaDelTipo(m.copy(llave = "loc-1")))
        assertEquals("-$50.00", LlegoDespues.importeConSigno(-5_000))
        assertEquals("+$80.00", LlegoDespues.importeConSigno(8_000))
    }

    // Codex v12 clientes r4 B1: «Ver más» pega renglones y avanza el cursor; el total y la diferencia son SIEMPRE los del bloque guardado.
    @Test
    fun `en pantalla Ver mas pega renglones pero el total y la diferencia son los del bloque guardado`() {
        val guardado = LoQueLlegoDespues(listOf(MovimientoQueLlegoDespues("PAY_IN", 100, cobro)), "c1", 300, 10)
        val mas = PaginasDeMas("s1", guardado, listOf(MovimientoQueLlegoDespues("PAY_IN", 200, cobro)), null)
        val junta = LlegoDespues.enPantalla(guardado, mas, "s1")
        assertEquals(listOf(100, 200), junta.movimientos.map { it.montoCents })
        assertNull(junta.siguiente)
        assertEquals(300, junta.totalCents)
        assertEquals(10, junta.diferenciaCents)
        assertEquals("otro bloque guardado: las páginas viejas no se pintan", guardado.copy(diferenciaCents = 99),
            LlegoDespues.enPantalla(guardado.copy(diferenciaCents = 99), mas, "s1"))
        assertEquals("otra caja", guardado, LlegoDespues.enPantalla(guardado, mas, "s2"))
    }

    @Test
    fun `aparatos sin conectar del servidor salen como linea informativa y sin el campo no sale nada`() {
        val raiz = obj("""{"success":true,"data":null,"aparatosSinConectar":[{"nombre":"Barra","ultimaVez":"${isoDe(haceMinutos(20))}"}]}""")
        val lineas = LlegoDespues.leerAparatosSinConectar(raiz)
        assertEquals(1, lineas.size)
        assertTrue(lineas.single(), lineas.single().startsWith("Última actividad de Barra: "))
        assertTrue(LlegoDespues.leerAparatosSinConectar(obj("""{"success":true,"data":null}""")).isEmpty())
    }

    @Test
    fun `el nombre del aparato se pinta tal cual y el eventoId se lee`() {
        val conEvento = renglon("PAY_OUT", "-50", "loc-retiro", aparato = "Barra").dropLast(1) + ",\"eventoId\":\"srv-ev-9\"}"
        val l = LlegoDespues.leer(obj(sesionCerradaJson(eventosDelCorte, llegoDespues = "[$conEvento]", total = "-50", diferencia = "50")))!!
        val m = l.movimientos.single()
        assertEquals("srv-ev-9", m.eventoId)
        assertTrue(LlegoDespues.detalle(m, cerrada).endsWith(" · Barra"))
    }

    /**
     * El retiro de ESTE aparato, hecho sin red y confirmado tras la firma, ya vive en Room con el id del SERVIDOR (perdió su llave). Con
     * `eventoId` se empata con su renglón: sale del corte y se ve una sola vez, abajo. Sin `eventoId` (servidor viejo), como antes.
     */
    @Test
    fun `P1 el retiro tardio ya confirmado se empata por eventoId y sale del corte`() {
        val retiro = eventoLocal("srv-ev-9", "srv-1", CashDrawerEventType.PAY_OUT.name, 5_000)
        val renglon = MovimientoQueLlegoDespues("PAY_OUT", -5_000, cobro, llave = "loc-retiro", eventoId = "srv-ev-9")
        val conEventoId = LlegoDespuesGuardado(LoQueLlegoDespues(listOf(renglon), totalCents = -5_000))
        assertTrue(conEventoId.quedoFuera(retiro))
        assertTrue("el que aquí quedó no registrado sale dos veces", conEventoId.quedoFuera(retiro.copy(type = CashDrawerEventType.PAY_OUT_NO_REGISTRADO.name)))
        val servidorViejo = LlegoDespuesGuardado(LoQueLlegoDespues(listOf(renglon.copy(eventoId = null)), totalCents = -5_000))
        assertFalse("sin eventoId ni lista del corte no se adivina", servidorViejo.quedoFuera(retiro))
        assertFalse("la apertura nunca sale", conEventoId.quedoFuera(eventoLocal("srv-ev-9", "srv-1", CashDrawerEventType.OPEN.name, 1)))
    }

    // MARK: - El corte firmado no se recalcula

    /** La caja firmada: $5,000 de fondo, contó $5,280 y el SERVIDOR firmó diferencia $0. En Room hay un retiro de $50 que llegó tarde. */
    private val caja = sesionLocal("srv-1", haceMinutos(600), status = "CLOSED").copy(actualAmountCents = 528_000, overShortCents = 0, closedAt = cerrada)
    private val conRetiroTardio = listOf(
        eventoLocal("srv-open", "srv-1", CashDrawerEventType.OPEN.name, FONDO_CENTS),
        eventoLocal("srv-venta", "srv-1", CashDrawerEventType.CASH_SALE.name, 28_000),
        eventoLocal("loc-retiro", "srv-1", CashDrawerEventType.PAY_OUT.name, 5_000),
    )

    @Test
    fun `P1 con firma del servidor el esperado es el suyo aunque Room tenga un retiro tardio`() {
        val firmado = CorteTicketBuilder.cifras(caja, conRetiroTardio, null, LlegoDespues.esperadoFirmadoCents(caja))
        assertEquals(528_000, firmado.esperadoCents)
        val sinFirma = CorteTicketBuilder.cifras(caja, conRetiroTardio, null)
        assertEquals("sin firma se calcula como siempre", 523_000, sinFirma.esperadoCents)
    }

    @Test
    fun `sin conteo no hay esperado firmado`() {
        assertNull(LlegoDespues.esperadoFirmadoCents(caja.copy(actualAmountCents = null)))
        assertNull(LlegoDespues.esperadoFirmadoCents(caja.copy(overShortCents = null)))
    }

    @Test
    fun `el papel imprime la diferencia firmada y la seccion de lo que llego despues`() {
        val l = LoQueLlegoDespues(
            listOf(MovimientoQueLlegoDespues("PAY_OUT", -5_000, cobro, llave = "loc-retiro", aparato = null)),
            siguiente = null,
            totalCents = -5_000,
            diferenciaCents = 5_000,
        )
        val papel = String(
            CorteTicketBuilder.build(
                session = caja,
                events = conRetiroTardio.filterNot { it.id == "loc-retiro" },
                tenders = emptyList(),
                venueName = "Un negocio",
                paperWidth = PaperWidth.MM80,
                isPartial = false,
                firmado = true,
                llegoDespues = l,
            ),
            Charsets.ISO_8859_1,
        )
        assertTrue(papel, papel.contains("LLEG"))
        assertTrue(papel, papel.contains("Aparato no disponible"))
        assertTrue(papel, papel.contains("sobrante $50.00"))
        assertFalse("la firma dice diferencia cero: ni sobrante ni faltante en el corte", papel.contains("Faltante"))
    }

    @Test
    fun `sin nada que llego despues el papel no trae la seccion`() {
        val papel = String(
            CorteTicketBuilder.build(
                session = caja,
                events = conRetiroTardio.take(2),
                tenders = emptyList(),
                venueName = "Un negocio",
                paperWidth = PaperWidth.MM80,
                isPartial = false,
                firmado = true,
                llegoDespues = LoQueLlegoDespues(),
            ),
            Charsets.ISO_8859_1,
        )
        assertFalse(papel, papel.contains("LLEG"))
    }

    // MARK: - El repositorio: guarda, filtra y pagina

    private fun historial(llegoDespues: String, siguiente: String?, total: String, diferencia: String) =
        """{"success":true,"sessions":[${sesionCerradaJson(eventosDelCorte, llegoDespues, siguiente, total, diferencia)}],"pagination":{"page":1,"pageSize":20,"total":1,"totalPages":1}}"""

    private fun daoConLaCajaFirmada() = FakeCashDrawerDao().apply {
        sessions["srv-1"] = caja
        listOf(
            eventoLocal("srv-open", "srv-1", CashDrawerEventType.OPEN.name, FONDO_CENTS, createdAt = haceMinutos(600)),
            eventoLocal("srv-venta", "srv-1", CashDrawerEventType.CASH_SALE.name, 28_000, createdAt = haceMinutos(300)),
            eventoLocal("srv-close", "srv-1", CashDrawerEventType.CLOSE.name, 528_000, createdAt = cerrada),
            // Un retiro de ESTE aparato, hecho sin red y confirmado después de la firma: ya con el id del SERVIDOR.
            eventoLocal("srv-retiro-tarde", "srv-1", CashDrawerEventType.PAY_OUT.name, 5_000, createdAt = haceMinutos(70)),
        ).forEach { events[it.id] = it }
    }

    @Test
    fun `P1 el historial guarda lo que llego despues y el retiro tardio sale del corte`() = runTest {
        val dao = daoConLaCajaFirmada()
        val almacen = AlmacenDelCierre()
        val rutas = mutableMapOf(
            "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            "/cash-drawer/history" to (200 to historial("[${renglon("PAY_OUT", "-50", "loc-retiro")}]", "c1", "-50", "50")),
        )
        val repo = cashDrawerRepo(dao, clienteDelCierre(mutableListOf()) { rutas }, secureStorage = almacen.st)

        repo.syncFromApi()
        val corte = repo.corteDe("srv-1")!!

        assertTrue("el SERVIDOR firmó: conteo y diferencia en la fila, sin cierre en la cola", corte.firmaDelServidor)
        assertFalse("el retiro tardío no va dentro del corte", corte.movimientos.any { it.id == "srv-retiro-tarde" })
        assertEquals(-5_000, corte.llegoDespues!!.totalCents)
        assertEquals(5_000, corte.llegoDespues!!.diferenciaCents)
        assertEquals(1, corte.llegoDespues!!.movimientos.size)
    }

    // Codex v12 clientes r4 B1: «Ver más» lee la página y NO escribe; una respuesta con otra diferencia (conteo corregido entre dos
    // lecturas) no toca lo guardado.
    @Test
    fun `Ver mas lee la pagina con sesionId y cursor y no cambia el disco`() = runTest {
        val dao = daoConLaCajaFirmada()
        val almacen = AlmacenDelCierre()
        val rutas = mutableMapOf(
            "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            "/cash-drawer/history" to (200 to historial("[${renglon("PAY_OUT", "-50", "loc-retiro")}]", "c1", "-130", "130")),
            "/cash-drawer/history?sesionId=srv-1&llegoDespuesCursor=c1" to
                (200 to historial("[${renglon("PAY_OUT", "-80", "loc-retiro-2")}]", null, "-200", "999")),
        )
        val repo = cashDrawerRepo(dao, clienteDelCierre(mutableListOf()) { rutas }, secureStorage = almacen.st)
        repo.syncFromApi()
        val enDisco = almacen.llegoDespues

        val pagina = repo.paginaDeLlegoDespues("srv-1", "c1")!!

        assertEquals(listOf(-8_000), pagina.movimientos.map { it.montoCents })
        assertEquals("el disco no cambia", enDisco, almacen.llegoDespues)
        val guardado = repo.corteDe("srv-1")!!.llegoDespues!!
        val enPantalla = LlegoDespues.enPantalla(guardado, PaginasDeMas("srv-1", guardado, pagina.movimientos, pagina.siguiente), "srv-1")
        assertEquals(listOf(-5_000, -8_000), enPantalla.movimientos.map { it.montoCents })
        assertEquals("la diferencia es la del bloque guardado", 13_000, enPantalla.diferenciaCents)
        assertEquals(-13_000, enPantalla.totalCents)
    }

    @Test
    fun `sin red Ver mas no trae nada y no cambia el disco`() = runTest {
        val dao = daoConLaCajaFirmada()
        val almacen = AlmacenDelCierre()
        val rutas = mutableMapOf(
            "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            "/cash-drawer/history" to (200 to historial("[${renglon("PAY_OUT", "-50", "loc-retiro")}]", "c1", "-130", "130")),
        )
        val repo = cashDrawerRepo(dao, clienteDelCierre(mutableListOf()) { rutas }, secureStorage = almacen.st)
        repo.syncFromApi()
        val enDisco = almacen.llegoDespues
        rutas.clear() // se fue la red

        assertNull(repo.paginaDeLlegoDespues("srv-1", "c1"))
        assertEquals(enDisco, almacen.llegoDespues)
        assertEquals(1, repo.corteDe("srv-1")!!.llegoDespues!!.movimientos.size)
    }

    // Codex v12 clientes r1 #3: un SERVIDOR de antes de D1 no manda `totalLlegoDespues` y todavía puede recalcular la diferencia.
    @Test
    fun `P1 un servidor viejo sin totalLlegoDespues no firma el corte`() = runTest {
        val dao = daoConLaCajaFirmada()
        val almacen = AlmacenDelCierre()
        val viejo = """{"success":true,"sessions":[${sesionCerradaJson(eventosDelCorte, total = null, diferencia = null)}]}"""
        val rutas = mutableMapOf(
            "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            "/cash-drawer/history" to (200 to viejo),
        )
        val repo = cashDrawerRepo(dao, clienteDelCierre(mutableListOf()) { rutas }, secureStorage = almacen.st)

        repo.syncFromApi()

        assertFalse("sin la clave: como antes de D1, sin frase", repo.corteDe("srv-1")!!.firmaDelServidor)
    }

    @Test
    fun `si el servidor deja de mandar la clave se borra la marca guardada`() = runTest {
        val dao = daoConLaCajaFirmada()
        val almacen = AlmacenDelCierre()
        val rutas = mutableMapOf(
            "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            "/cash-drawer/history" to (200 to historial("[]", null, "0", "0")),
        )
        val repo = cashDrawerRepo(dao, clienteDelCierre(mutableListOf()) { rutas }, secureStorage = almacen.st)
        repo.syncFromApi()
        assertTrue(repo.corteDe("srv-1")!!.firmaDelServidor)

        rutas["/cash-drawer/history"] = 200 to """{"success":true,"sessions":[${sesionCerradaJson(eventosDelCorte, total = null, diferencia = null)}]}"""
        repo.syncFromApi()

        assertFalse(repo.corteDe("srv-1")!!.firmaDelServidor)
    }

    // El historial trae los ~20 cortes más recientes y es el único que escribe «Llegó después». Un corte firmado que ya no viene en él
    // conserva lo último que se supo, pero lo que le llegue tarde ya no baja a la tablet: la pantalla manda al panel. Con el corte en el
    // historial (aunque no le haya llegado nada), o sin firma, no.
    @Test
    fun `P2 el corte firmado que ya no trae el historial manda al panel y el que si trae no`() = runTest {
        val dao = daoConLaCajaFirmada()
        val almacen = AlmacenDelCierre()
        val rutas = mutableMapOf(
            "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            "/cash-drawer/history" to (200 to historial("[]", null, "0", "0")),
        )
        val repo = cashDrawerRepo(dao, clienteDelCierre(mutableListOf()) { rutas }, secureStorage = almacen.st)
        repo.syncFromApi()
        assertTrue(repo.corteDe("srv-1")!!.firmaDelServidor)
        assertFalse("con dato, aunque no llegó nada: no sale", repo.corteDe("srv-1")!!.llegoDespuesEnElPanel)

        val otras = (1..20).joinToString(",") { sesionCerradaJson("").replace("\"id\":\"srv-1\"", "\"id\":\"srv-o$it\"") }
        rutas["/cash-drawer/history"] = 200 to """{"success":true,"sessions":[$otras]}"""
        repo.syncFromApi()
        val fuera = repo.corteDe("srv-1")!!
        assertTrue("sigue firmado", fuera.firmaDelServidor)
        assertTrue("fuera del historial y firmado: sale", fuera.llegoDespuesEnElPanel)
        assertFalse("los que sí trajo: no sale", repo.corteDe("srv-o1")!!.llegoDespuesEnElPanel)

        almacen.porVerificar = """["srv-1"]"""
        assertFalse("sin firma: no sale", repo.corteDe("srv-1")!!.llegoDespuesEnElPanel)

        rutas["/cash-drawer/history"] = 200 to historial("[]", null, "0", "0")
        repo.syncFromApi()
        assertFalse("vuelve a venir en el historial: no sale", repo.corteDe("srv-1")!!.llegoDespuesEnElPanel)
    }

    @Test
    fun `el cierre con un servidor de D1 queda firmado al momento y sin red`() = runTest {
        val dao = FakeCashDrawerDao().apply {
            sessions["srv-1"] = caja.copy(status = "OPEN", actualAmountCents = null, overShortCents = null, closedAt = null)
            events["srv-open"] = eventoLocal("srv-open", "srv-1", CashDrawerEventType.OPEN.name, FONDO_CENTS, createdAt = haceMinutos(600))
        }
        val almacen = AlmacenDelCierre()
        val rutas = mutableMapOf(
            "/cash-drawer/close" to (200 to """{"success":true,"data":${sesionCerradaJson(eventosDelCorte)}}"""),
        )
        val repo = cashDrawerRepo(dao, clienteDelCierre(mutableListOf()) { rutas }, secureStorage = almacen.st)

        repo.closeSession("srv-1", 528_000, null)
        rutas.clear() // se fue la red

        assertTrue(repo.corteDe("srv-1")!!.firmaDelServidor)
        assertFalse("el corte recién cerrado tiene su dato: no manda al panel", repo.corteDe("srv-1")!!.llegoDespuesEnElPanel)
    }

    // Codex v12 clientes r2 B4: el bloque guardado vive mientras viva la fila de su caja (sin recorte a 50).
    @Test
    fun `P1 el bloque guardado no se recorta mientras viva la fila de su caja`() = runTest {
        val dao = daoConLaCajaFirmada()
        val almacen = AlmacenDelCierre()
        val rutas = mutableMapOf(
            "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            "/cash-drawer/history" to (200 to historial("[]", null, "0", "0")),
        )
        val repo = cashDrawerRepo(dao, clienteDelCierre(mutableListOf()) { rutas }, secureStorage = almacen.st)
        repo.syncFromApi()
        val otras = (1..60).joinToString(",") { sesionCerradaJson("").replace("\"id\":\"srv-1\"", "\"id\":\"srv-o$it\"") }
        rutas["/cash-drawer/history"] = 200 to """{"success":true,"sessions":[$otras]}"""
        repo.syncFromApi()
        rutas.clear() // sin red

        assertTrue("la fila sigue: su frase también", repo.corteDe("srv-1")!!.firmaDelServidor)

        dao.sessions.remove("srv-o1")
        rutas["/cash-drawer/current"] = 200 to """{"success":true,"data":null}"""
        rutas["/cash-drawer/history"] = 200 to historial("[]", null, "0", "0")
        repo.syncFromApi()
        assertFalse("sin su fila, su bloque se va", almacen.llegoDespues!!.contains("\"srv-o1\""))
        assertTrue(almacen.llegoDespues!!.contains("\"srv-o2\""))
    }

    // Codex v12 clientes r3 B4: la CAJERA cierra mientras el historial poda. La poda lee las filas vigentes dentro del mismo candado
    // que escribe el bloque del cierre: nunca usa una lista de cuando la caja seguía abierta para borrar el bloque recién guardado.
    @Test
    fun `P1 un cierre a media poda del historial conserva su firma`() = runTest {
        val llamadas = mutableListOf<LlamadaCapturada>()
        val leyo = CompletableDeferred<Unit>()
        val sigue = CompletableDeferred<Unit>()
        val dao = object : FakeCashDrawerDao() {
            override suspend fun idsDeCajasNoAbiertas(venueId: String): List<String> {
                val ids = super.idsDeCajasNoAbiertas(venueId)
                // La poda del historial ya leyó (srv-1 abierta) y se detiene hasta que el cierre haga lo que pueda.
                if (!leyo.isCompleted && llamadas.any { it.path.endsWith("/history") } && leyo.complete(Unit)) sigue.await()
                return ids
            }
        }.apply {
            sessions["srv-1"] = caja.copy(status = "OPEN", actualAmountCents = null, overShortCents = null, closedAt = null)
            events["srv-open"] = eventoLocal("srv-open", "srv-1", CashDrawerEventType.OPEN.name, FONDO_CENTS, createdAt = haceMinutos(600))
        }
        val almacen = AlmacenDelCierre()
        val rutas = mapOf(
            // `/current` no contesta (500): la sincronización sigue con el historial sin tocar la caja abierta.
            "/cash-drawer/current" to (500 to """{"success":false}"""),
            "/cash-drawer/history" to (200 to """{"success":true,"sessions":[]}"""),
            "/cash-drawer/close" to (200 to """{"success":true,"data":${sesionCerradaJson(eventosDelCorte)}}"""),
        )
        val repo = cashDrawerRepo(dao, clienteDelCierre(llamadas) { rutas }, secureStorage = almacen.st)

        val sync = async { repo.syncFromApi() }
        leyo.await()
        val cierre = async { repo.closeSession("srv-1", 528_000, null) }
        // Sin el candado, el cierre termina aquí (fila y bloque); con él, espera a que la poda acabe.
        withContext(Dispatchers.Default) { withTimeoutOrNull(1_000) { while (!cierre.isCompleted) delay(10) } }
        sigue.complete(Unit)
        sync.await()
        cierre.await()

        assertTrue("el corte recién cerrado conserva «Este corte ya no cambia»", repo.corteDe("srv-1")!!.firmaDelServidor)
    }

    // Codex v12 clientes r3 B7: cuánto pesa lo guardado. Los ids del corte sí se usan aunque no haya llegado nada tarde (una venta de
    // este aparato que el SERVIDOR todavía no conoce no entra al corte firmado), así que se guardan. Producción, cortes cerrados en 90
    // días (8-dic): 12.7 movimientos en promedio, 30 el p90, 44 el p99, ids de 25 caracteres. Si este número cambia, revisa que 1,000
    // cortes de un día cargado sigan debajo de ~1 MB.
    @Test
    fun `lo guardado pesa menos de 1 MB con 1000 cortes de un dia cargado`() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        fun id(n: Int) = "c" + n.toString().padStart(24, '0')
        fun bloque(caja: Int, movimientos: Int) =
            LlegoDespuesGuardado(LoQueLlegoDespues(diferenciaCents = -1_234), (0 until movimientos).map { id(caja * 1_000 + it) })

        val unCorte = json.encodeToString(MAPA_DE_LLEGO_DESPUES, mapOf(id(0) to bloque(0, 13))).length
        val milCortes = json.encodeToString(
            MAPA_DE_LLEGO_DESPUES,
            (0 until 1_000).associate { id(it) to bloque(it, 30) },
        ).length

        assertEquals("un corte promedio (13 movimientos)", 446, unCorte)
        assertEquals("1,000 cortes de 30 movimientos (p90)", 921_001, milCortes)
    }

    @Test
    fun `con el cierre en la cola no hay firma aunque la fila traiga numeros`() = runTest {
        val dao = daoConLaCajaFirmada()
        val almacen = AlmacenDelCierre()
        val repo = cashDrawerRepo(dao, clienteDelCierre(mutableListOf()) { emptyMap() }, secureStorage = almacen.st)
        almacen.porVerificar = """["srv-1"]"""
        assertFalse(repo.corteDe("srv-1")!!.firmaDelServidor)
    }

    @Test
    fun `la hoja de cerrar caja lee los aparatos sin conectar y si falla no trae nada`() = runTest {
        val almacen = AlmacenDelCierre()
        val rutas = mutableMapOf(
            "/cash-drawer/current" to (200 to """{"success":true,"data":null,"aparatosSinConectar":[{"nombre":"Barra","ultimaVez":"${isoDe(haceMinutos(20))}"}]}"""),
        )
        val repo: CashDrawerRepository = cashDrawerRepo(FakeCashDrawerDao(), clienteDelCierre(mutableListOf()) { rutas }, secureStorage = almacen.st)
        assertEquals(1, repo.aparatosSinConectar().size)
        rutas.clear()
        assertTrue(repo.aparatosSinConectar().isEmpty())
    }
}
