package com.avoqado.pos.printing.data

import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrinterInfo
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** «La libreta» (Task 16) por defecto no espera nada de nadie — relajado a propósito en las
 *  pruebas que no la conciernen; las que SÍ la conciernen viven al final del archivo y verifican
 *  contra su propio mock, no contra éste. */
private fun reporteDeComandasFalso(): ReporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)

class ReintentoDeComandaTest {

    private val cocinaPrinterInfo = PrinterInfo(
        id = "pr_cocina",
        name = "Cocina Printer",
        connectionType = "NETWORK",
        address = "192.168.1.50:9100",
    )
    private val cocinaStation = StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_cocina", copies = 1)
    private val config = PrintConfig(printers = listOf(cocinaPrinterInfo), stations = listOf(cocinaStation))

    private val tacoLine = ConsolidatedLine("Taco", 2, emptyList(), null, listOf("oi_1"))
    private val cervezaLine = ConsolidatedLine("Cerveza", 1, emptyList(), null, listOf("oi_2"))

    private val planCocina = TicketPlan(stationId = "st_cocina", unrouted = false, lines = listOf(tacoLine))
    private val planBarra = TicketPlan(stationId = "st_barra", unrouted = false, lines = listOf(cervezaLine))
    private val planes = listOf(planCocina, planBarra)

    private fun exito(): ComandaPrinter.Result = ComandaPrinter.Result(
        attempted = planes.size,
        printed = planes.size,
        skippedNoPrinter = 0,
        lastError = null,
    )

    private fun fallo(
        estacion: String,
        causa: String? = null,
        planesQueFallaron: List<TicketPlan> = listOf(planCocina),
    ): ComandaPrinter.Result = ComandaPrinter.Result(
        attempted = planes.size,
        printed = 0,
        skippedNoPrinter = 0,
        lastError = causa,
        failedStations = listOf(estacion),
        failedPlans = planesQueFallaron,
    )

    private fun saltada(estacion: String): ComandaPrinter.Result = ComandaPrinter.Result(
        attempted = 1,
        printed = 0,
        skippedNoPrinter = 1,
        lastError = null,
        skippedStations = listOf(estacion),
        // Un plan SALTADO nunca entra a failedPlans — no hay impresora que reintentar.
    )

    @Test
    fun `si sale al primer intento no espera ni reintenta`() = runTest {
        val esperas = mutableListOf<Long>()
        val printer = ComandaPrinterFalso(resultados = listOf(exito()))
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { esperas += it }, reporteDeComandas = reporteDeComandasFalso())

        val estado = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap())

        assertEquals(EstadoDeComanda.Salio, estado)
        assertEquals(emptyList<Long>(), esperas)
        assertEquals(1, printer.llamadas)
    }

    @Test
    fun `si el primero truena y el segundo sale, sale sola sin molestar a nadie`() = runTest {
        val esperas = mutableListOf<Long>()
        val printer = ComandaPrinterFalso(resultados = listOf(fallo("Cocina"), exito()))
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { esperas += it }, reporteDeComandas = reporteDeComandasFalso())

        val estado = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap())

        assertEquals(EstadoDeComanda.Salio, estado)
        assertEquals(listOf(2_000L), esperas)
        assertEquals(2, printer.llamadas)
    }

    /** Codex r12 #2: la app puede morir mientras espera su turno; lo que ya salió no puede seguir apuntado como pendiente. */
    @Test
    fun `lo que falta queda guardado antes de esperar su turno`() = runTest {
        val printer = mockk<ComandaPrinter> {
            coEvery { printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
                fallo("Barra", planesQueFallaron = listOf(planBarra))
        }
        val sut = ReintentoDeComanda(printer, esperar = { }, reporteDeComandas = reporteDeComandasFalso())
        val guardado = mutableListOf<List<String?>>()

        val job = launch {
            sut.insistir(
                planes, config, "ORD-1", "Mesa 5", null, emptyMap(), turno = TurnoDeTiempo(mutableSetOf()),
                alFaltar = { t -> guardado += t.planes.map { it.stationId } },
            )
        }
        testScheduler.runCurrent() // nadie le da el turno: se queda esperando

        assertEquals(listOf(listOf<String?>("st_cocina", "st_barra"), listOf<String?>("st_barra")), guardado)
        job.cancel()
    }

    /** Codex r5 #2: a Cocina le quitaron su impresora y Barra tronó. Mientras esperan su turno, en disco se siguen debiendo las dos. */
    @Test
    fun `P1 la hoja sin impresora no se borra del disco al esperar su turno`() = runTest {
        val sut = queContesta(
            ComandaPrinter.Result(
                attempted = 2, printed = 0, skippedNoPrinter = 1, lastError = "apagada", failedStations = listOf("Barra"), failedPlans = listOf(planBarra),
                skippedStations = listOf("Cocina"), skippedPlans = planes.filter { it.stationId == "st_cocina" },
            ),
        )
        val guardado = mutableListOf<TrabajoPendiente>()

        val job = launch {
            sut.insistir(
                planes, config, "ORD-1", "Mesa 5", null, emptyMap(), turno = TurnoDeTiempo(mutableSetOf()), seDebia = true,
                alFaltar = { guardado += it },
            )
        }
        testScheduler.runCurrent()

        assertEquals(planes.toSet(), guardado.last().planes.toSet())
        assertEquals(emptyList<String>(), guardado.last().saltadas)
        job.cancel()
    }

    /**
     * hz:ffa5d034:D7: cada hoja se avisa UNA vez, antes de esperar. Lo que tronó o se saltó no se avisa. La libreta va primero: lleva
     * las hojas de todas las estaciones y no espera a la base (Codex r1 #2).
     */
    @Test
    fun `P1 alSalir dice solo lo que salio, despues de la libreta y antes de cada espera`() = runTest {
        val planPostres = TicketPlan(stationId = "st_postres", unrouted = false, lines = listOf(ConsolidatedLine("Pastel", 1, emptyList(), null, listOf("oi_3"))))
        val primero = ComandaPrinter.Result(
            attempted = 3, printed = 1, hojas = 1, skippedNoPrinter = 1, lastError = "apagada",
            failedStations = listOf("Barra"), failedPlans = listOf(planBarra),
            skippedStations = listOf("Postres"), skippedPlans = listOf(planPostres),
        )
        val printer = ComandaPrinterFalso(resultados = listOf(primero, fallo("Barra", planesQueFallaron = listOf(planBarra)), exito()))
        val pasos = mutableListOf<String>()
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { pasos += "espera" }, reporteDeComandas = reporteDeComandasFalso())

        sut.insistir(
            planes + planPostres, config, "ORD-1", "En tienda", null, emptyMap(),
            alFaltar = { t -> pasos += "falta " + t.planes.joinToString { it.stationId!! } },
            alCambiarEstado = { if (it == EstadoDeComanda.Salio || it is EstadoDeComanda.NoSalio) pasos += "termina" },
            alSalir = { salieron -> pasos += "salió " + salieron.joinToString { it.stationId!! } },
        )

        assertEquals(
            listOf(
                "falta st_cocina, st_barra, st_postres", "falta st_barra", "salió st_cocina", "espera", "falta st_barra", "espera",
                "termina", "salió st_barra",
            ),
            pasos,
        )
    }

    @Test
    fun `algoSalio con una copia de dos`() = runTest {
        // Cocina sale en el primer intento; Barra truena las seis veces. El último resultado sólo lleva Barra (printed=0),
        // pero lo de Cocina ya está en papel: soltar la comanda repetiría Cocina.
        val parcial = ComandaPrinter.Result(
            attempted = 2, printed = 1, hojas = 1, skippedNoPrinter = 0, lastError = "sin papel",
            failedStations = listOf("Barra"), failedPlans = listOf(planBarra),
        )
        val soloBarra = fallo("Barra", causa = "sin papel", planesQueFallaron = listOf(planBarra))
        val printer = ComandaPrinterFalso(resultados = listOf(parcial) + List(5) { soloBarra })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

        val estado = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap())

        val noSalio = estado as EstadoDeComanda.NoSalio
        assertTrue(noSalio.algoSalio)
        assertEquals(listOf(planBarra), noSalio.trabajo?.planes)
    }

    @Test
    fun `algoSalio es falso si ninguna hoja salio`() = runTest {
        val printer = ComandaPrinterFalso(resultados = List(6) { fallo("Cocina", causa = "timeout") })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

        val estado = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap())

        assertEquals(false, (estado as EstadoDeComanda.NoSalio).algoSalio)
    }

    @Test
    fun `se rinde tras seis intentos y reporta la causa REAL del ultimo`() = runTest {
        val printer = ComandaPrinterFalso(resultados = List(6) { fallo("Cocina", causa = "timeout 192.168.1.141:9100") })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

        val estado = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap())

        val fallo = estado as EstadoDeComanda.NoSalio
        assertEquals(listOf("Cocina"), fallo.estaciones)
        assertEquals("timeout 192.168.1.141:9100", fallo.causa)
        assertEquals("ORD-1", fallo.orderNumber)
        // El aviso tiene que poder reimprimir SÓLO lo que faltó — si `trabajo` fuera nulo, el
        // botón «Volver a imprimir» no tendría qué mandar.
        assertEquals(listOf(planCocina), fallo.trabajo?.planes)
        assertEquals(6, printer.llamadas)
    }

    @Test
    fun `solo reintenta las estaciones que TRONARON, no las que ya salieron`() = runTest {
        val printer = ComandaPrinterFalso(
            resultados = listOf(fallo("Cocina", planesQueFallaron = listOf(planCocina)), exito()),
        )
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

        sut.insistir(listOf(planCocina, planBarra), config, "ORD-1", "En tienda", null, emptyMap())

        // El segundo intento manda SOLO el plan de cocina — reimprimir barra seria un ticket duplicado.
        assertEquals(listOf(planCocina), printer.planesDelIntento(2))
    }

    @Test
    fun `una estacion SALTADA no se reintenta ni una vez`() = runTest {
        val printer = ComandaPrinterFalso(resultados = listOf(saltada("Barra")))
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

        val estado = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap())

        assertEquals(1, printer.llamadas)
        assertTrue(estado is EstadoDeComanda.NoSalio)
    }

    @Test
    fun `P2 si TODAS las que no salieron se saltaron la causa dice que no hay impresora`() = runTest {
        val printer = ComandaPrinterFalso(resultados = listOf(saltada("Cocina")))
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

        val estado = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap()) as EstadoDeComanda.NoSalio

        assertEquals("Esa estación no tiene impresora: revisa la configuración de impresoras.", estado.causa)
    }

    @Test
    fun `P2 si una tronó de verdad y otra se saltó la causa es la real`() = runTest {
        val mixto = ComandaPrinter.Result(
            attempted = 2, printed = 0, skippedNoPrinter = 1, lastError = "timeout",
            failedStations = listOf("Cocina"), skippedStations = listOf("Barra"), failedPlans = listOf(planCocina),
        )
        val printer = ComandaPrinterFalso(resultados = listOf(mixto))
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

        val estado = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap(), maxIntentos = 1) as EstadoDeComanda.NoSalio

        assertEquals("timeout", estado.causa)
    }

    /**
     * P1 de la ronda de arreglo 1: `alCambiarEstado` no tenía NI UNA prueba, y es justo lo que
     * la Tarea 4 usa para pintarle al cajero "Reintentando la comanda de Cocina · intento 2 de 6".
     * Aquí se fija la secuencia completa: cada `Insistiendo` trae el intento QUE SIGUE (no el que
     * ya se hizo), el tope real (`INTENTOS_MAXIMOS`), y las estaciones del fallo MÁS RECIENTE —no
     * las del primer tropiezo, que es justo lo que un cajero necesita ver actualizado en pantalla.
     * Y el estado final (`Salio`) SIEMPRE se emite, no sólo se retorna.
     */
    @Test
    fun `la secuencia de Insistiendo trae el intento y las estaciones del momento, y el final SIEMPRE se emite`() = runTest {
        val estados = mutableListOf<EstadoDeComanda>()
        val printer = ComandaPrinterFalso(
            resultados = listOf(
                // Intento 1: se manda TODO y truenan las dos.
                ComandaPrinter.Result(
                    attempted = 2, printed = 0, skippedNoPrinter = 0, lastError = "timeout",
                    failedStations = listOf("Cocina", "Barra"),
                    failedPlans = listOf(planCocina, planBarra),
                ),
                // Intento 2: se reintentan las DOS y sólo queda Barra — así las estaciones del
                // aviso cambian de verdad, sin fabricar un estado imposible (un intento no puede
                // reportar como fallido un plan que no recibió; el helper ahora lo exige).
                ComandaPrinter.Result(
                    attempted = 2, printed = 1, hojas = 1, skippedNoPrinter = 0, lastError = "sin papel",
                    failedStations = listOf("Barra"),
                    failedPlans = listOf(planBarra),
                ),
                exito(),
            ),
        )
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

        val estadoFinal = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap()) { estados += it }

        assertEquals(
            listOf(
                // Tras el intento 1 (Cocina) se avisa que YA VIENE el intento 2 — no el 1, que
                // acaba de terminar. Y las estaciones son las de ESTE fallo, no un eco del anterior.
                EstadoDeComanda.Insistiendo(2, PoliticaDeReintento.INTENTOS_MAXIMOS, listOf("Cocina", "Barra"), "ORD-1"),
                // Tras el intento 2 se avisa el 3 — ya sólo con Barra, no con las dos.
                EstadoDeComanda.Insistiendo(3, PoliticaDeReintento.INTENTOS_MAXIMOS, listOf("Barra"), "ORD-1"),
                EstadoDeComanda.Salio,
            ),
            estados,
        )
        assertEquals(EstadoDeComanda.Salio, estadoFinal)
        assertEquals(estados.last(), estadoFinal)
    }

    /** El otro lado de la misma moneda: cuando se rinde, lo ÚLTIMO que oye la pantalla es el NoSalio real. */
    @Test
    fun `cuando se rinde, el ultimo estado emitido es NoSalio con las estaciones y la causa reales`() = runTest {
        val estados = mutableListOf<EstadoDeComanda>()
        val printer = ComandaPrinterFalso(resultados = List(6) { fallo("Cocina", causa = "timeout 192.168.1.141:9100") })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

        val estadoFinal = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap()) { estados += it }

        val ultimoEstado = estados.last() as EstadoDeComanda.NoSalio
        assertEquals(listOf("Cocina"), ultimoEstado.estaciones)
        assertEquals("timeout 192.168.1.141:9100", ultimoEstado.causa)
        assertEquals("ORD-1", ultimoEstado.orderNumber)
        assertEquals(listOf(planCocina), ultimoEstado.trabajo?.planes)
        assertEquals(estados.last(), estadoFinal)
        // 5 Insistiendo (rumbo a los intentos 2..6) y luego se rinde — el intento 6 no anuncia un
        // 7 que nunca va a pasar.
        assertEquals(5, estados.count { it is EstadoDeComanda.Insistiendo })
    }

    /**
     * Ronda de arreglo 1 (Important, decisión del founder/coordinador): el KDS necesita poder
     * capar los intentos a 1 — sin tablet hermana, insistir retendría la reclamación del pedido
     * hasta ~50 s en vez de soltarla en segundos. `maxIntentos=1` debe comportarse EXACTAMENTE
     * como el mostrador se comportaba ANTES de que existiera el reintento: un solo intento, sin
     * esperar, sin emitir `Insistiendo`.
     */
    @Test
    fun `con maxIntentos 1 no hay reintentos — un solo intento y se rinde de una vez`() = runTest {
        val estados = mutableListOf<EstadoDeComanda>()
        val esperas = mutableListOf<Long>()
        val printer = ComandaPrinterFalso(resultados = List(6) { fallo("Cocina", causa = "timeout") })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { esperas += it }, reporteDeComandas = reporteDeComandasFalso())

        val estadoFinal = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap(), maxIntentos = 1) {
            estados += it
        }

        assertEquals(1, printer.llamadas)
        assertEquals(emptyList<Long>(), esperas)
        assertTrue(estados.none { it is EstadoDeComanda.Insistiendo })
        val finalNoSalio = estadoFinal as EstadoDeComanda.NoSalio
        assertEquals(listOf("Cocina"), finalNoSalio.estaciones)
        assertEquals("timeout", finalNoSalio.causa)
        assertEquals("ORD-1", finalNoSalio.orderNumber)
        assertEquals(listOf(planCocina), finalNoSalio.trabajo?.planes)
    }

    /** El default sigue siendo el de siempre: `PoliticaDeReintento.INTENTOS_MAXIMOS` (6, ~1 min). */
    @Test
    fun `sin pasar maxIntentos el tope sigue siendo el de PoliticaDeReintento`() = runTest {
        val printer = ComandaPrinterFalso(resultados = List(6) { fallo("Cocina", causa = "timeout") })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

        sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap())

        assertEquals(PoliticaDeReintento.INTENTOS_MAXIMOS, printer.llamadas)
    }

    // MARK: - «La libreta» (Task 16): AL TERMINAR, insistir() reporta — nunca a media insistencia

    @Test
    fun `al salir reporta UN agregado, sin estacion, con el venueId y el orderId reales`() = runTest {
        val reporte = mockk<ReporteDeComandas>(relaxed = true)
        val printer = ComandaPrinterFalso(resultados = listOf(exito()))
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporte)

        sut.insistir(
            planes, config, "ORD-1", "En tienda", null, emptyMap(),
            venueId = "venue-1", orderId = "order-1",
        )

        coVerify(exactly = 1) {
            reporte.reportar(
                venueId = "venue-1",
                orderId = "order-1",
                orderNumber = "ORD-1",
                estado = EstadoDeComanda.Salio,
                intentos = 1,
                stationId = null,
                printerId = null,
            )
        }
    }

    @Test
    fun `al rendirse reporta UNA vez POR ESTACION que de verdad tronó, con su stationId`() = runTest {
        val reporte = mockk<ReporteDeComandas>(relaxed = true)
        val printer = ComandaPrinterFalso(resultados = List(6) { fallo("Cocina", causa = "timeout") })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporte)

        val estadoFinal = sut.insistir(
            planes, config, "ORD-1", "En tienda", null, emptyMap(),
            venueId = "venue-1", orderId = "order-1",
        )

        coVerify(exactly = 1) {
            reporte.reportar(
                venueId = "venue-1",
                orderId = "order-1",
                orderNumber = "ORD-1",
                estado = estadoFinal,
                intentos = PoliticaDeReintento.INTENTOS_MAXIMOS,
                stationId = "st_cocina",
                printerId = null,
            )
        }
    }

    /** hz:d97109a2:D3: la «estación» de una impresora de la caja es del aparato: el SERVIDOR no la conoce. */
    @Test
    fun `D3 una impresora de la caja se reporta sin estacion`() = runTest {
        val reporte = mockk<ReporteDeComandas>(relaxed = true)
        val deLaCaja = planes.take(1).map { it.copy(stationId = "impresora:2") }
        val printer = ComandaPrinterFalso(resultados = List(6) {
            ComandaPrinter.Result(attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "timeout",
                failedStations = listOf("Barra"), failedPlans = deLaCaja)
        })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporte)

        sut.insistir(deLaCaja, config, "ORD-1", "En tienda", null, emptyMap(), venueId = "venue-1", orderId = "order-1")

        coVerify(exactly = 1) { reporte.reportar("venue-1", "order-1", "ORD-1", any(), any(), stationId = null, printerId = null) }
    }

    @Test
    fun `una estacion SALTADA sin failedPlans reporta AGREGADO en vez de no reportar nada`() = runTest {
        val reporte = mockk<ReporteDeComandas>(relaxed = true)
        val printer = ComandaPrinterFalso(resultados = listOf(saltada("Barra")))
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = reporte)

        val estadoFinal = sut.insistir(
            planes, config, "ORD-1", "En tienda", null, emptyMap(),
            venueId = "venue-1", orderId = "order-1",
        )

        coVerify(exactly = 1) {
            reporte.reportar(
                venueId = "venue-1",
                orderId = "order-1",
                orderNumber = "ORD-1",
                estado = estadoFinal,
                intentos = 1,
                stationId = null,
                printerId = null,
            )
        }
    }

    // MARK: - hz:ffa5d034:D2: quitan la impresora para cambiarla

    private fun sinImpresora(vararg planes: Pair<TicketPlan, String>) = ComandaPrinter.Result(
        attempted = planes.size, printed = 0, skippedNoPrinter = planes.size, lastError = null,
        skippedStations = planes.map { it.second }, skippedPlans = planes.map { it.first },
    )

    private fun queContesta(vararg resultados: ComandaPrinter.Result) =
        ReintentoDeComanda(ComandaPrinterFalso(resultados = resultados.toList()).comandaPrinter, esperar = { }, reporteDeComandas = reporteDeComandasFalso())

    /** Tronó, y mientras insistía quitaron su impresora: se sigue debiendo, con la copia que faltaba. */
    @Test
    fun `lo que trono y se quedo sin impresora se sigue debiendo`() = runTest {
        val trono = fallo("Barra", planesQueFallaron = listOf(planBarra)).copy(copiasPendientes = mapOf("st_barra" to 1))

        val estado = queContesta(trono, sinImpresora(planBarra to "Barra"))
            .insistir(planes, config, "ORD-1", "En tienda", null, emptyMap(), negocioSinCocina = { true }) as EstadoDeComanda.NoSalio

        assertEquals(listOf(planBarra), estado.trabajo?.planes)
        assertEquals(mapOf("st_barra" to 1), estado.trabajo?.copiasPendientes)
        assertEquals("si por fin sale, no queda nada por decir", emptyList<String>(), estado.trabajo?.saltadas)
        assertEquals(listOf("Barra"), estado.estaciones)
        assertEquals("no es una tienda: se avisa", false, estado.sinImpresoraDeCocina)
    }

    /** El reloj encuentra la hoja sin impresora: no le quita el reintento. Una estación que NUNCA la tuvo sí se queda como hoy. */
    @Test
    fun `lo que ya se debia no pierde su reintento al quitar la impresora, lo que nunca tuvo impresora no se guarda`() = runTest {
        val sinNada = sinImpresora(planBarra to "Barra")

        val reloj = queContesta(sinNada).insistir(
            listOf(planBarra), config, "ORD-1", "En tienda", null, emptyMap(), maxIntentos = 1,
            copiasPendientesIniciales = mapOf("st_barra" to 2), seDebia = true,
        ) as EstadoDeComanda.NoSalio
        assertEquals(listOf(planBarra), reloj.trabajo?.planes)
        assertEquals(mapOf("st_barra" to 2), reloj.trabajo?.copiasPendientes)

        val primera = queContesta(sinNada).insistir(listOf(planBarra), config, "ORD-1", "En tienda", null, emptyMap()) as EstadoDeComanda.NoSalio
        assertEquals(null, primera.trabajo)
    }

    /**
     * Codex r9: la libreta no le cede la hoja a nadie. Si su pantalla tampoco la tiene, la saca ella misma de RESPALDO en otra impresora,
     * con las copias que faltaban; si no hay ninguna, se sigue debiendo entera. Un «¡MARCHAR!» no va a pantallas: espera su impresora.
     */
    @Test
    fun `sin impresora y sin pantalla la libreta saca el respaldo y si no puede la sigue debiendo`() = runTest {
        val barra = StationInfo(id = "st_barra", name = "Barra", printerId = "pr_barra", hasKitchenDisplay = true)
        val conBarra = config.copy(stations = config.stations + barra)
        suspend fun intento(sinPantalla: Boolean, respaldo: ComandaPrinter.Result?, marcha: String? = null): Pair<EstadoDeComanda, List<Pair<Boolean, Map<String?, Int>>>> {
            val llamadas = mutableListOf<Pair<Boolean, Map<String?, Int>>>()
            val impresor = mockk<ComandaPrinter> {
                coEvery { printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                    val deRespaldo = secondArg<PrintConfig>().stations.any { it.respaldoLocal }
                    llamadas += deRespaldo to arg<Map<String?, Int>>(6)
                    if (deRespaldo) respaldo!! else sinImpresora(planBarra to "Barra")
                }
            }
            val estado = ReintentoDeComanda(impresor, esperar = { }, reporteDeComandas = reporteDeComandasFalso()).reintentar(
                TrabajoPendiente(
                    planes = listOf(planBarra), copiasPendientes = mapOf("st_barra" to 2), config = conBarra, orderNumber = "ORD-1", orderType = "En tienda",
                    serverName = null, comboNames = emptyMap(), venueId = null, orderId = null, marcha = marcha,
                ),
                seDebia = true, suPantallaNoLaTiene = { sinPantalla },
            )
            return estado to llamadas
        }
        val salio = ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null, hojas = 2)
        val dos = mapOf<String?, Int>("st_barra" to 2)
        assertEquals(EstadoDeComanda.Salio to listOf(false to dos, true to dos), intento(sinPantalla = true, respaldo = salio))

        val trono = fallo("Barra", planesQueFallaron = listOf(planBarra)).copy(copiasPendientes = mapOf("st_barra" to 1))
        for ((caso, faltan) in listOf(
            intento(sinPantalla = true, respaldo = sinImpresora(planBarra to "Barra")) to 2,
            intento(sinPantalla = true, respaldo = trono) to 1,
            intento(sinPantalla = false, respaldo = null) to 2,
            intento(sinPantalla = true, respaldo = null, marcha = "Postres") to 2,
        )) {
            val debe = (caso.first as EstadoDeComanda.NoSalio).trabajo!!
            assertEquals(listOf(planBarra), debe.planes)
            assertEquals(mapOf("st_barra" to faltan), debe.copiasPendientes)
            assertEquals("la estación no se queda marcada de respaldo", conBarra, debe.config)
        }
    }

    /** Como siempre: «sólo pantalla» y ni una impresora en la caja. Es de su fila, que se la sigue ofreciendo a la pantalla. */
    @Test
    fun `solo pantalla sin ninguna impresora no se queda en la libreta`() = runTest {
        val estado = queContesta(sinImpresora(planBarra to "Barra")).reintentar(
            TrabajoPendiente(
                planes = listOf(planBarra), config = config.copy(stations = listOf(StationInfo(id = "st_barra", name = "Barra", hasKitchenDisplay = true, respaldoLocal = true))),
                orderNumber = "ORD-1", orderType = "En tienda", serverName = null, comboNames = emptyMap(), venueId = null, orderId = null,
            ),
            seDebia = true, suPantallaNoLaTiene = { true }, leLlegaSola = { true },
        ) as EstadoDeComanda.NoSalio
        assertEquals(null, estado.trabajo)
        assertEquals("y eso es lo que se dice", ReintentoDeComanda.CAUSA_SU_PANTALLA, estado.causa)
    }

    // MARK: - hz:74e85c6b:D2: sin en qué imprimirla, su copia sigue buscando a su pantalla

    @Test
    fun `solo pantalla sin impresora dice que le llega sola, y no lo promete si su copia no esta guardada`() = runTest {
        for ((guardada, causa) in listOf(true to ReintentoDeComanda.CAUSA_SU_PANTALLA, false to ReintentoDeComanda.CAUSA_SIN_IMPRESORA)) {
            val estado = queContesta(sinImpresora(planBarra to "Barra")).insistir(
                listOf(planBarra), barraDeRespaldo, "ORD-1", "Mesa 5", null, emptyMap(), leLlegaSola = { guardada },
            ) as EstadoDeComanda.NoSalio
            assertEquals(causa, estado.causa)
            assertEquals(listOf("Barra"), estado.estaciones)
            assertEquals("no hay hoja que volver a mandar", null, estado.trabajo)
        }
    }

    @Test
    fun `si ademas falta una estacion de impresora la causa es la de siempre`() = runTest {
        val estado = queContesta(sinImpresora(planCocina to "Cocina", planBarra to "Barra"))
            .insistir(planes, barraDeRespaldo, "ORD-1", "Mesa 5", null, emptyMap(), leLlegaSola = { true }) as EstadoDeComanda.NoSalio
        assertEquals(ReintentoDeComanda.CAUSA_SIN_IMPRESORA, estado.causa)
    }

    /** Se cae el WiFi: Cocina truena y Barra no tiene en qué. Cuando la hoja de Cocina por fin sale, lo único que falta le llega solo a Barra. */
    @Test
    fun `si la otra estacion por fin imprime, lo que queda conserva su causa`() = runTest {
        val sut = queContesta(fallo("Cocina", causa = "timeout") + sinImpresora(planBarra to "Barra"), fallo("Cocina", causa = "timeout"), exito())
        val primera = sut.insistir(planes, barraDeRespaldo, "ORD-1", "Mesa 5", null, emptyMap(), maxIntentos = 1, leLlegaSola = { true }) as EstadoDeComanda.NoSalio
        assertEquals("timeout", primera.causa)

        val sigueCaida = sut.reintentar(primera.trabajo!!) as EstadoDeComanda.NoSalio
        assertEquals("la misma hoja: la libreta no crece en cada intento", primera.trabajo, sigueCaida.trabajo)

        val alSalir = sut.reintentar(sigueCaida.trabajo!!) as EstadoDeComanda.NoSalio
        assertEquals(listOf("Barra"), alSalir.estaciones)
        assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, alSalir.causa)
        assertEquals(null, alSalir.trabajo)
    }

    /** Sin la promesa del principio (su copia no se guardó), tampoco se inventa después. */
    @Test
    fun `lo que se salto sin copia guardada no la promete al salir la otra estacion`() = runTest {
        val sut = queContesta(fallo("Cocina") + sinImpresora(planBarra to "Barra"), exito())
        val primera = sut.insistir(planes, config, "ORD-1", "Mesa 5", null, emptyMap(), maxIntentos = 1) as EstadoDeComanda.NoSalio
        assertEquals(ReintentoDeComanda.CAUSA_SIN_IMPRESORA, (sut.reintentar(primera.trabajo!!) as EstadoDeComanda.NoSalio).causa)
    }

    // MARK: - hz:74e85c6b:D2 (Codex código r1 #7): su pantalla la pudo recibir mientras salía la hoja anterior

    private val barraDeRespaldo = config.copy(stations = config.stations + StationInfo(id = "st_barra", name = "Barra", hasKitchenDisplay = true, respaldoLocal = true))

    /** Anota en [pasos] cada hoja que sale o truena, y las esperas. [alImprimir]: lo que pasa mientras sale una hoja. */
    private fun anotando(pasos: MutableList<String>, truenan: Boolean = false, alImprimir: () -> Unit = {}): ReintentoDeComanda {
        val impresor = mockk<ComandaPrinter> {
            coEvery { printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                val hojas = firstArg<List<TicketPlan>>()
                pasos += hojas.map { (if (truenan) "truena " else "sale ") + it.stationId }
                alImprimir()
                ComandaPrinter.Result(
                    attempted = hojas.size, printed = if (truenan) 0 else hojas.size, skippedNoPrinter = 0, lastError = "timeout".takeIf { truenan },
                    failedStations = if (truenan) hojas.map { it.stationId!! } else emptyList(), failedPlans = if (truenan) hojas else emptyList(),
                    hojas = if (truenan) 0 else hojas.size,
                )
            }
        }
        return ReintentoDeComanda(impresor, esperar = { pasos += "espera" }, reporteDeComandas = reporteDeComandasFalso())
    }

    @Test
    fun `P1 la hoja de respaldo no empieza si su pantalla la recibio mientras salia la de otra estacion`() = runTest {
        val pasos = mutableListOf<String>()
        val salieron = mutableListOf<TicketPlan>()
        var laTiene = false

        val estado = anotando(pasos, alImprimir = { laTiene = true }).insistir(
            listOf(planBarra, planCocina), barraDeRespaldo, "ORD-1", "Mesa 5", null, emptyMap(),
            alSalir = { salieron += it }, yaEnSuPantalla = { pasos += "mira ${it.stationId}"; laTiene },
        )

        assertEquals("primero la que sale siempre; la de respaldo se revisa al último", listOf("sale st_cocina", "mira st_barra"), pasos)
        assertEquals(EstadoDeComanda.Salio, estado)
        assertEquals("no se da por salida: se marcaría y se escondería de la pantalla que la tiene", listOf(planCocina), salieron)
    }

    @Test
    fun `P1 si su pantalla la recibe entre un intento y otro ya no se insiste con su hoja`() = runTest {
        val pasos = mutableListOf<String>()
        var miradas = 0

        val estado = anotando(pasos, truenan = true).insistir(
            planes, barraDeRespaldo, "ORD-1", "Mesa 5", null, emptyMap(), maxIntentos = 3, yaEnSuPantalla = { ++miradas > 1 },
        ) as EstadoDeComanda.NoSalio

        assertEquals(listOf("truena st_cocina", "truena st_barra", "espera", "truena st_cocina", "espera", "truena st_cocina"), pasos)
        assertEquals("sólo se sigue debiendo la de Cocina", listOf(planCocina), estado.trabajo?.planes)
    }

    /** Sin poder leer no se sabe: esa hoja espera a la siguiente vuelta, con las copias que debía. La de la otra estación no la espera. */
    @Test
    fun `P1 si no se puede revisar su pantalla solo se pospone la hoja de respaldo`() = runTest {
        val pasos = mutableListOf<String>()

        val estado = anotando(pasos).reintentar(
            TrabajoPendiente(
                planes = planes, copiasPendientes = mapOf("st_barra" to 2), config = barraDeRespaldo, orderNumber = "ORD-1", orderType = "Mesa 5",
                serverName = null, comboNames = emptyMap(), venueId = null, orderId = null,
            ),
            seDebia = true, yaEnSuPantalla = { null },
        ) as EstadoDeComanda.NoSalio

        assertEquals(listOf("sale st_cocina"), pasos)
        assertEquals(listOf(planBarra), estado.trabajo?.planes)
        assertEquals(mapOf("st_barra" to 2), estado.trabajo?.copiasPendientes)
        assertEquals(listOf("Barra"), estado.estaciones)
    }

    /**
     * Codex código r2 #7: quitaron Barra ([config] sólo trae Cocina). No se sabe si su hoja era de respaldo, así que se pregunta; sin poder leer, sale (duplicado, nunca
     * pérdida). La de una impresora de la caja no es de ninguna estación: no se pregunta.
     */
    @Test
    fun `P1 la hoja de una estacion que ya no existe se revisa, y sin poder leer sale`() = runTest {
        val deLaCaja = planCocina.copy(stationId = IMPRESORA_DE_LA_CAJA + "p1")
        for ((laTiene, sale) in listOf(true to false, false to true, null to true)) {
            val pasos = mutableListOf<String>()
            val estado = anotando(pasos).insistir(
                listOf(planBarra, deLaCaja), config, "ORD-1", "Mesa 5", null, emptyMap(), yaEnSuPantalla = { pasos += "mira ${it.stationId}"; laTiene },
            )
            assertEquals("laTiene=$laTiene", listOf("sale impresora:p1", "mira st_barra") + listOf("sale st_barra").filter { sale }, pasos)
            assertEquals(EstadoDeComanda.Salio, estado)
        }
    }

    /** Es otra orden: que la pantalla ya tenga la comanda no dice que la mandaron preparar. */
    @Test
    fun `P1 la hoja de un tiempo que se marcha sale aunque su pantalla ya tenga la comanda`() = runTest {
        val pasos = mutableListOf<String>()
        anotando(pasos).insistir(listOf(planBarra), barraDeRespaldo, "ORD-1", "Mesa 5", null, emptyMap(), marcha = "Postres", yaEnSuPantalla = { true })
        assertEquals(listOf("sale st_barra"), pasos)
    }

    /** La impresora le debe papel a un tiempo anterior. Cada hoja se manda aparte: ninguna de las detenidas puede darse por salida. */
    @Test
    fun `P1 lo que espera a que se desocupe la impresora sale despues, tambien la hoja de respaldo`() = runTest {
        val enCola = mutableListOf<List<String?>>()
        val impresor = mockk<ComandaPrinter> {
            coEvery { printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                val hojas = firstArg<List<TicketPlan>>()
                val detenidos = if (arg<Set<String>>(8).isEmpty()) emptyList() else hojas
                if (detenidos.isEmpty()) enCola += hojas.map { it.stationId }
                val salen = hojas.size - detenidos.size
                ComandaPrinter.Result(attempted = salen, printed = salen, skippedNoPrinter = 0, lastError = null, hojas = salen, detenidos = detenidos)
            }
        }
        val salieron = mutableListOf<TicketPlan>()

        val estado = ReintentoDeComanda(impresor, esperar = { }, reporteDeComandas = reporteDeComandasFalso()).insistir(
            planes, barraDeRespaldo, "ORD-1", "Mesa 5", null, emptyMap(),
            turno = TurnoDeTiempo(mutableSetOf("la de la caja")).apply { adelante.complete(Unit) }, alSalir = { salieron += it }, yaEnSuPantalla = { false },
        )

        assertEquals(EstadoDeComanda.Salio, estado)
        assertEquals(listOf(listOf("st_cocina"), listOf("st_barra")), enCola)
        assertEquals(planes, salieron)
    }
}

/**
 * Doble local de [ComandaPrinter]: devuelve los [resultados] preprogramados EN ORDEN (uno por
 * llamada) y registra cuántas veces se le llamó y con qué planes en cada una.
 *
 * 🔴 `ComandaPrinter` es una `class` FINAL (no `open`, no interfaz) — Kotlin no permite
 * subclasificarla, así que este doble no puede EXTENDERLA. Por dentro arma un mock de MockK, que
 * en JVM sí puede interceptar una clase final (el mismo truco que ya usa `ComandaPrinterTest`
 * para `PrinterService`, otra clase final) y lo expone en [comandaPrinter] para inyectárselo a
 * `ReintentoDeComanda`, que sigue dependiendo del tipo concreto tal como pide el brief.
 */
private class ComandaPrinterFalso(private val resultados: List<ComandaPrinter.Result>) {

    var llamadas = 0
        private set

    private val planesPorIntento = mutableListOf<List<TicketPlan>>()

    val comandaPrinter: ComandaPrinter = mockk {
        coEvery { printComandas(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            val recibidos = firstArg<List<TicketPlan>>()
            planesPorIntento += recibidos
            val resultado = resultados[llamadas]
            // 🔴 Un intento NO puede reportar como fallido un plan que nunca recibió. Sin esta
            // comprobación, una prueba puede fijar un estado IMPOSIBLE y pasar sin ejercitar
            // nada — pasó de verdad: la prueba de la secuencia devolvía `planBarra` en un
            // intento que sólo llevaba `planCocina`, y aun así acusaba en verde.
            val intrusos = resultado.failedPlans.filterNot { it in recibidos }
            require(intrusos.isEmpty()) {
                "El intento ${llamadas + 1} recibió ${recibidos.map { it.stationId }} pero el " +
                    "resultado dice que fallaron ${intrusos.map { it.stationId }} — estado imposible."
            }
            resultado.also { llamadas++ }
        }
    }

    /** Los planes que se mandaron en el intento número [numeroDeIntento] (1-based). */
    fun planesDelIntento(numeroDeIntento: Int): List<TicketPlan> = planesPorIntento[numeroDeIntento - 1]
}

// ═══════════════════════════════════════════════════════════════════════════════════════════
// Ronda de arreglo tras la auditoría de Codex (gpt-6-astra, 2026-09-07): P1 #1, #2 y #3.
// Los tres salen de la MISMA raíz — el estado `NoSalio` no sabía QUÉ faltó ni DE QUÉ venta,
// sólo nombres para pintar en pantalla. Con eso, el veredicto olvidaba estaciones saltadas y
// el botón «Volver a imprimir» tenía que adivinar reconstruyendo el carrito ACTUAL.
// ═══════════════════════════════════════════════════════════════════════════════════════════

class ReintentoDeComandaRondaDeArregloTest {

    private val cocinaPrinterInfo = PrinterInfo("pr_cocina", "Cocina Printer", "NETWORK", "192.168.1.50:9100")
    private val cocinaStation = StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_cocina", copies = 1)
    private val config = PrintConfig(printers = listOf(cocinaPrinterInfo), stations = listOf(cocinaStation))

    private val planCocina = TicketPlan("st_cocina", false, listOf(ConsolidatedLine("Taco", 2, emptyList(), null, listOf("oi_1"))))
    private val planBarra = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Cerveza", 1, emptyList(), null, listOf("oi_2"))))
    private val planes = listOf(planCocina, planBarra)

    /**
     * P1 #1 de Codex. Barra se SALTA en el intento 1 (sin impresora resoluble) y Cocina falla.
     * El intento 2 sólo lleva Cocina, que sale. El veredicto se calculaba sobre el ÚLTIMO
     * resultado, así que Barra —que nunca imprimió— desaparecía y el cajero veía «Salio».
     *
     * 🔴 Es el bug original regresando por otra puerta: una comanda que no salió y nadie avisa.
     */
    @Test
    fun `P1 una estacion SALTADA en el primer intento no desaparece del veredicto`() = runTest {
        val intento1 = ComandaPrinter.Result(
            attempted = 2, printed = 0, skippedNoPrinter = 1, lastError = "timeout",
            failedStations = listOf("Cocina"), skippedStations = listOf("Barra"),
            failedPlans = listOf(planCocina),
        )
        val intento2 = ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        val printer = ComandaPrinterFalso(listOf(intento1, intento2))
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = mockk(relaxed = true))

        val estado = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap())

        assertTrue("Barra nunca imprimió y el veredicto dijo que todo salió", estado is EstadoDeComanda.NoSalio)
        assertEquals(listOf("Barra"), (estado as EstadoDeComanda.NoSalio).estaciones)
    }

    /**
     * D28 (Codex código r2 #1 y #2): el veredicto dice QUÉ planes se saltaron, sumando los intentos y por plan (no por nombre),
     * para que la caja sepa con certeza qué salió. Barra se salta en el intento 1; el intento 2 sólo lleva Cocina, que sale.
     */
    @Test
    fun `P1 D28 NoSalio dice que planes se saltaron, sumando los intentos`() = runTest {
        val intento1 = ComandaPrinter.Result(
            attempted = 2, printed = 0, skippedNoPrinter = 1, lastError = "timeout",
            failedStations = listOf("Cocina"), skippedStations = listOf("Barra"),
            failedPlans = listOf(planCocina), skippedPlans = listOf(planBarra),
        )
        val intento2 = ComandaPrinter.Result(attempted = 1, printed = 1, hojas = 1, skippedNoPrinter = 0, lastError = null)
        val printer = ComandaPrinterFalso(listOf(intento1, intento2))
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = mockk(relaxed = true))

        val estado = sut.insistir(planes, config, "ORD-1", "En tienda", null, emptyMap()) as EstadoDeComanda.NoSalio

        assertEquals(listOf(planBarra), estado.saltados)
        assertEquals("no cuenta para equals: el aviso sigue siendo el mismo", estado, estado.copy())
    }

    /**
     * P1 #2 de Codex. El aviso tiene que llevar EXACTAMENTE lo que faltó — nunca el lote
     * entero. Si Cocina imprimió y Barra no, reenviar todo le manda a Cocina un ticket
     * duplicado, y en una cocina eso es un platillo de más.
     */
    @Test
    fun `P1 NoSalio lleva SOLO los planes que faltaron, nunca los que si salieron`() = runTest {
        val soloBarraFalla = ComandaPrinter.Result(
            attempted = 2, printed = 1, hojas = 1, skippedNoPrinter = 0, lastError = "sin papel",
            failedStations = listOf("Barra"), failedPlans = listOf(planBarra),
        )
        val printer = ComandaPrinterFalso(List(PoliticaDeReintento.INTENTOS_MAXIMOS) { soloBarraFalla })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = mockk(relaxed = true))

        val estado = sut.insistir(planes, config, "ORD-7", "En tienda", "Ana", emptyMap(), venueId = "v1", orderId = "o1")

        val trabajo = (estado as EstadoDeComanda.NoSalio).trabajo
        assertEquals("sin el trabajo pendiente, reimprimir tiene que adivinar", listOf(planBarra), trabajo?.planes)
        assertEquals("ORD-7", trabajo?.orderNumber)
        assertEquals("Ana", trabajo?.serverName)
        assertEquals("o1", trabajo?.orderId)
    }

    /**
     * P1 #2/#3 de Codex. Reintentar a mano manda ese trabajo y NADA MÁS: ni el lote original,
     * ni el carrito que el cajero tenga enfrente en ese momento.
     */
    @Test
    fun `P1 reintentar manda EXACTAMENTE los planes pendientes, no el lote entero`() = runTest {
        val soloBarraFalla = ComandaPrinter.Result(
            attempted = 2, printed = 1, hojas = 1, skippedNoPrinter = 0, lastError = "sin papel",
            failedStations = listOf("Barra"), failedPlans = listOf(planBarra),
        )
        val printer = ComandaPrinterFalso(List(PoliticaDeReintento.INTENTOS_MAXIMOS + 1) { soloBarraFalla })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = mockk(relaxed = true))
        val fallo = sut.insistir(planes, config, "ORD-7", "En tienda", null, emptyMap()) as EstadoDeComanda.NoSalio
        val llamadasAntes = printer.llamadas

        sut.reintentar(fallo.trabajo!!, maxIntentos = 1)

        assertEquals("reintentar tiene que mandar exactamente un lote", llamadasAntes + 1, printer.llamadas)
        assertEquals(listOf(planBarra), printer.planesDelIntento(llamadasAntes + 1))
    }

    /**
     * P1 #1 de la 2ª auditoría de Codex (2026-09-07). El arreglo de las copias sólo protegía los
     * intentos del MISMO ciclo automático; el reintento manual arranca un ciclo nuevo, y ahí
     * volvía a mandar las copias que ya habían salido.
     */
    @Test
    fun `P1 el trabajo congelado lleva las copias que faltan, para que reimprimir no las repita`() = runTest {
        val faltaUna = ComandaPrinter.Result(
            attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "sin papel",
            failedStations = listOf("Cocina"), failedPlans = listOf(planCocina),
            copiasPendientes = mapOf<String?, Int>("st_cocina" to 1),
        )
        val printer = ComandaPrinterFalso(List(PoliticaDeReintento.INTENTOS_MAXIMOS) { faltaUna })
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = mockk(relaxed = true))

        val fallo = sut.insistir(listOf(planCocina), config, "ORD-9", "En tienda", null, emptyMap()) as EstadoDeComanda.NoSalio

        assertEquals(
            "sin esto, «Volver a imprimir» reimprime las copias que ya salieron",
            mapOf<String?, Int>("st_cocina" to 1),
            fallo.trabajo?.copiasPendientes,
        )
    }

    /**
     * P1 #2 de la 2ª auditoría. `saltadas` vivía sólo dentro de una llamada a `insistir`: al
     * reintentar a mano, la estación sin impresora desaparecía del veredicto y el aviso se
     * borraba entero aunque esa estación nunca hubiera impreso.
     */
    @Test
    fun `P1 una estacion saltada sigue contando al reintentar A MANO`() = runTest {
        val cocinaFallaBarraSaltada = ComandaPrinter.Result(
            attempted = 2, printed = 0, skippedNoPrinter = 1, lastError = "timeout",
            failedStations = listOf("Cocina"), skippedStations = listOf("Barra"),
            failedPlans = listOf(planCocina),
        )
        val printer = ComandaPrinterFalso(
            List(PoliticaDeReintento.INTENTOS_MAXIMOS) { cocinaFallaBarraSaltada } +
                // El reintento manual: Cocina ya se reparó y sale.
                ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null),
        )
        val sut = ReintentoDeComanda(printer.comandaPrinter, esperar = { }, reporteDeComandas = mockk(relaxed = true))
        val fallo = sut.insistir(planes, config, "ORD-9", "En tienda", null, emptyMap()) as EstadoDeComanda.NoSalio
        assertEquals(listOf("Barra"), fallo.trabajo?.saltadas)

        val trasReintentar = sut.reintentar(fallo.trabajo!!, maxIntentos = 1)

        assertTrue(
            "Cocina imprimió y el aviso desapareció entero, con Barra todavía sin comanda",
            trasReintentar is EstadoDeComanda.NoSalio,
        )
        assertEquals(listOf("Barra"), (trasReintentar as EstadoDeComanda.NoSalio).estaciones)
    }
}
