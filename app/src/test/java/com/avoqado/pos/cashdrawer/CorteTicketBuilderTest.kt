package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.CuentaDelCierre
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.UnpaidAreaTicket
import com.avoqado.pos.cashdrawer.data.UnpaidAreaTickets
import com.avoqado.pos.cashdrawer.data.ValesDelDia
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.printing.data.model.PaperWidth
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lo que sale IMPRESO en el corte.
 *
 * Estos tests existen porque el corte parcial y la impresión del corte se
 * escribieron sin una impresora enfrente: leen los bytes ESC/POS que se le
 * mandan al papel, que es lo único que el cajero va a tener en la mano. Un
 * "compila" no dice nada sobre si el ticket miente.
 */
class CorteTicketBuilderTest {

    private val abierta = CashDrawerSessionEntity(
        id = "s1",
        venueId = "v1",
        deviceName = "Caja 1",
        openedByStaffId = "st1",
        openedByName = "Main Owner",
        openedAt = 1_785_000_000_000L,
        startingAmountCents = 50_000,
    )

    private val cerrada = abierta.copy(
        closedAt = 1_785_010_000_000L,
        actualAmountCents = 55_000,
    )

    private fun evento(type: CashDrawerEventType, cents: Int) = CashDrawerEventEntity(
        id = "e-${type.name}-$cents",
        sessionId = "s1",
        venueId = "v1",
        type = type.name,
        amountCents = cents,
        note = null,
        staffId = "st1",
        staffName = "Main Owner",
        createdAt = 1_785_005_000_000L,
    )

    private val eventos = listOf(
        evento(CashDrawerEventType.CASH_SALE, 3_000),
        evento(CashDrawerEventType.CASH_SALE, 2_000),
        evento(CashDrawerEventType.PAY_IN, 1_000),
        evento(CashDrawerEventType.PAY_OUT, 1_000),
    )

    private val tenders = listOf(
        // Los totales INCLUYEN la propina; `tipsCents` dice cuánta de ella es.
        CashDrawerRepository.TenderRow("CASH", 5_000, tipsCents = 300),
        CashDrawerRepository.TenderRow("CREDIT_CARD", 12_000, tipsCents = 1_500),
        CashDrawerRepository.TenderRow("DEBIT_CARD", 3_000, tipsCents = 200),
        CashDrawerRepository.TenderRow("BANK_TRANSFER", 800),
    )

    private fun papel(
        session: CashDrawerSessionEntity = cerrada,
        tenders: List<CashDrawerRepository.TenderRow>? = this.tenders,
        isPartial: Boolean = false,
        events: List<CashDrawerEventEntity> = eventos,
        showExpected: Boolean = true,
        sinConfirmar: Boolean = false,
        valesSinCobrar: UnpaidAreaTickets? = null,
        paperWidth: PaperWidth = PaperWidth.MM80,
        // El día de los vales: 1-dic-2026 en la zona por defecto de las pruebas (America/Mexico_City empieza a las 06:00 UTC).
        diaDeLosVales: String = "2026-12-01T06:00:00.000Z",
        textoSinConteo: String = CorteTicketBuilder.SIN_CONTEO,
    ): String = String(
        CorteTicketBuilder.build(
            textoSinConteo = textoSinConteo,
            session = session,
            events = events,
            tenders = tenders,
            venueName = "Restaurante El Atole",
            paperWidth = paperWidth,
            isPartial = isPartial,
            showExpected = showExpected,
            sinConfirmar = sinConfirmar,
            valesSinCobrar = valesSinCobrar?.let { ValesDelDia(it, diaDeLosVales) },
        ),
        Charsets.ISO_8859_1,
    )

    // MARK: - Corte parcial (lectura X)

    /**
     * Sin esta marca, dos tickets del mismo día se confunden y alguien cuadra
     * su turno contra el equivocado.
     */
    @Test
    fun `el corte parcial se identifica y avisa que la caja sigue abierta`() {
        val t = papel(session = abierta, isPartial = true)
        assertTrue("debe titularse parcial", t.contains("CORTE PARCIAL"))
        assertTrue("debe avisar que no cerró", t.contains("LA CAJA SIGUE ABIERTA"))
    }

    /**
     * El dinero todavía no se cuenta: imprimir un "Faltante" aquí le inventaría
     * un descuadre a alguien que no ha hecho nada mal.
     */
    @Test
    fun `el corte parcial NO imprime conteo real ni diferencia`() {
        val t = papel(session = abierta, isPartial = true)
        assertFalse("no debe haber conteo", t.contains("Conteo real"))
        assertFalse("no debe acusar faltante", t.contains("Faltante"))
        assertFalse("ni sobrante", t.contains("Sobrante"))
        assertTrue("sí dice cuánto debería haber", t.contains("Efectivo esperado"))
        assertTrue("y qué hacer después", t.contains("cierra la caja"))
    }

    /** hz:f6af617a:D1 — 80 mm con «Recorrer a la derecha» en 5: caben 43 columnas, y de 48 la impresora partía cada importe en dos renglones. */
    @Test
    fun `en 80 mm con margen ningun renglon del corte se pasa de lo que queda`() {
        val t = String(
            CorteTicketBuilder.build(
                session = cerrada, events = eventos, tenders = tenders, venueName = "Un negocio", paperWidth = PaperWidth.MM80,
                isPartial = false, leftMarginChars = 5,
            ),
            Charsets.ISO_8859_1,
        )
        val conImporte = t.lines().map { l -> l.filter { it >= ' ' } }.filter { Regex("""\s\s-?\$[\d,.]+$""").containsMatchIn(it) }
        assertTrue("hay renglones que medir", conImporte.size >= 4)
        // Un comando pegado al renglón (negritas, alineación) deja a lo más unas letras de más: 48 columnas no pasan.
        conImporte.forEach { assertTrue("«$it»", it.trimStart().length <= 43 + 2) }
        // Lo fijo más largo del corte son 45 letras: se parte por palabras.
        assertTrue(t.contains("y le tocan al personal. Repártelas al\ncerrar.\n"))
    }

    // MARK: - Corte definitivo (Z)

    /** hz:de3ca3e4:D1 (Codex t14 r1 #2): cerrada por otro aparato sin conteo aquí. Nunca «Conteo real $0.00» ni un faltante. */
    @Test
    fun `la caja cerrada sin conteo no inventa conteo ni faltante`() {
        val sinConteo = cerrada.copy(actualAmountCents = null, overShortCents = null)
        val t = papel(session = sinConteo)
        // Codex t14 r2 #7: sin la marca (p. ej. un cierre automático) dice «Sin conteo» a secas; «otro aparato» sólo con la marca.
        assertTrue(t.contains("Sin conteo"))
        assertFalse(t.contains("la cerr"))
        assertTrue(papel(session = sinConteo, textoSinConteo = CorteTicketBuilder.textoSinConteo(true)).contains("Sin conteo: la cerr"))
        assertFalse("no hay conteo que imprimir", t.contains("Conteo real"))
        assertFalse(t.contains("Faltante"))
        assertFalse(t.contains("Sobrante"))
        assertTrue(CorteTicketBuilder.sinConteo(sinConteo))
        assertFalse("con conteo sí se calcula", CorteTicketBuilder.sinConteo(cerrada))
        assertFalse("abierta no es «sin conteo»", CorteTicketBuilder.sinConteo(abierta))
    }

    @Test
    fun `el corte definitivo sí lleva conteo y diferencia`() {
        val t = papel()
        assertTrue(t.contains("CORTE DE CAJA"))
        assertFalse(t.contains("LA CAJA SIGUE ABIERTA"))
        assertTrue(t.contains("Conteo real"))
        // esperado = 500 inicial + 50 ventas + 10 ingreso - 10 egreso = 550;
        // contado 550 → sin diferencia
        assertTrue("cuadre exacto", t.contains("Diferencia"))
    }

    /**
     * Un retiro más grande que el fondo deja el esperado en negativo. Antes el papel decía
     * «$-100.00»; la pantalla ya decía «-$100.00». Ahora los dos dicen lo mismo.
     */
    @Test
    fun `P2 un esperado negativo lleva el signo antes del simbolo`() {
        val t = papel(
            session = cerrada.copy(startingAmountCents = 0, actualAmountCents = 0),
            events = listOf(evento(CashDrawerEventType.PAY_OUT, 10_000)),
        )
        assertTrue(t, t.contains("-\$100.00"))
        assertFalse(t, t.contains("\$-"))
    }

    @Test
    fun `un faltante se nombra faltante`() {
        val t = papel(session = cerrada.copy(actualAmountCents = 54_000))
        assertTrue(t.contains("Faltante"))
        assertFalse(t.contains("Sobrante"))
    }

    // MARK: - D2 (ensayo 16-nov, `hz:033d44ca:D9`): el corte sin internet

    /**
     * La cajera cerró sin internet contando el efectivo de TRES tablets; esta sólo conoce el suyo y decía «Sobrante $410.00»
     * (el servidor cerró en $0.00 al volver). Sin confirmar no se nombra sobrante ni faltante: es una diferencia por confirmar, y el
     * aviso dice que falta el efectivo de los otros aparatos.
     */
    @Test
    fun `D2 sin conexion el papel no acusa sobrante ni faltante y nombra a los otros aparatos`() {
        for (contado in listOf(55_000 + 41_000, 55_000 - 4_500)) {
            val t = papel(session = cerrada.copy(actualAmountCents = contado), sinConfirmar = true)
            assertFalse(t, t.contains("Sobrante"))
            assertFalse(t, t.contains("Faltante"))
            assertTrue(t, t.contains("Dif. por confirmar"))
            assertTrue(t, t.contains("otros aparatos"))
        }
        val t = papel(session = cerrada.copy(actualAmountCents = 55_000 + 41_000), sinConfirmar = true)
        assertTrue("con su signo", t.contains("+\$410.00"))
    }

    @Test
    fun `D2 con conexion el sobrante se sigue nombrando sobrante`() {
        val t = papel(session = cerrada.copy(actualAmountCents = 55_000 + 41_000))
        assertTrue(t.contains("Sobrante"))
        assertFalse(t.contains("por confirmar"))
    }

    @Test
    fun `D2 la etiqueta de la diferencia en pantalla`() {
        assertEquals("Diferencia por confirmar", CorteTicketBuilder.etiquetaDeDiferencia(41_000, sinConfirmar = true))
        assertEquals("Diferencia por confirmar", CorteTicketBuilder.etiquetaDeDiferencia(-4_500, sinConfirmar = true))
        assertEquals("Diferencia", CorteTicketBuilder.etiquetaDeDiferencia(0, sinConfirmar = true))
        assertEquals("Sobrante", CorteTicketBuilder.etiquetaDeDiferencia(41_000, sinConfirmar = false))
        assertEquals("Faltante", CorteTicketBuilder.etiquetaDeDiferencia(-4_500, sinConfirmar = false))
        assertTrue(CorteTicketBuilder.AVISO_SIN_CONFIRMAR.contains("otros aparatos"))
        // El papel de 58 mm lleva 32 caracteres por renglón.
        CorteTicketBuilder.TICKET_SIN_CONFIRMAR.forEach { assertTrue(it, it.length <= 32) }
    }

    // MARK: - Desglose por método

    /**
     * El bug original: el ticket colapsaba todo en Efectivo/Tarjeta/Otros, así
     * que débito y crédito quedaban sumados y una transferencia desaparecía
     * dentro de "Otros" — justo lo que hace falta para cuadrar con el banco.
     */
    @Test
    fun `el desglose imprime un renglon por metodo real`() {
        val t = papel()
        assertTrue(t.contains("Efectivo"))
        assertTrue(t.contains("Tarjeta de crédito"))
        assertTrue(t.contains("Tarjeta de débito"))
        assertTrue(t.contains("Transferencia"))
        assertFalse("ya no debe existir la cubeta genérica", t.contains("Otros"))
    }

    @Test
    fun `el desglose va ordenado de mayor a menor`() {
        val t = papel()
        val credito = t.indexOf("Tarjeta de crédito")
        val efectivo = t.indexOf("Efectivo esperado").let { t.indexOf("Efectivo") }
        val debito = t.indexOf("Tarjeta de débito")
        val transferencia = t.indexOf("Transferencia")
        assertTrue("crédito (120) antes que efectivo (50)", credito < efectivo)
        assertTrue("efectivo (50) antes que débito (30)", efectivo < debito)
        assertTrue("débito (30) antes que transferencia (8)", debito < transferencia)
    }

    // MARK: - Sin conexión

    /**
     * Sin el desglose del server el POS NO sabe cuánto se cobró con tarjeta.
     * Imprimir "Tarjeta $0.00" sería mentir, y el dueño cerraría el turno
     * creyendo que no hubo un solo cobro con terminal.
     */
    @Test
    fun `sin desglose del server el ticket lo dice en vez de inventar ceros`() {
        // `null` = NO SE PUDO consultar. Distinto de una lista vacía (ver el test de abajo).
        val t = papel(tenders = null)
        assertFalse("no debe afirmar que no hubo tarjeta", t.contains("Tarjeta de crédito"))
        assertTrue("avisa por qué falta", t.contains("No se pudo consultar"))
        assertTrue("y que aparecerá luego", t.contains("volver a imprimirlo con conexión"))
        assertTrue("el efectivo sí es confiable", t.contains("Efectivo"))
        assertTrue("y el resumen se etiqueta como parcial", t.contains("(EFECTIVO)"))
    }

    /**
     * 🔴 El ticket NO puede decir "sin conexión" cuando SÍ la había.
     *
     * Antes una lista vacía significaba las dos cosas —"no se pudo preguntar" y "el servidor
     * contestó que no hubo cobros"— y el papel imprimía el aviso de desconexión sobre un corte
     * perfectamente consultado. El ticket se queda en el cajón como comprobante: un aviso falso
     * ahí es peor que en pantalla, porque nadie puede volver a comprobarlo después.
     */
    @Test
    fun `si el server contesta que no hubo cobros el ticket no habla de conexion`() {
        val t = papel(tenders = emptyList(), events = eventos.filterNot { it.type == CashDrawerEventType.CASH_SALE.name })
        assertTrue("dice lo que de verdad pasó", t.contains("No hubo cobros en este corte"))
        assertFalse("y NO culpa a la conexión", t.contains("No se pudo consultar"))
        assertFalse("ni al desconectarse", t.contains("Sin conexión"))
        // El servidor SÍ contestó, así que el resumen es total, no sólo del efectivo.
        assertFalse("el resumen no es parcial", t.contains("(EFECTIVO)"))
    }

    /** hz:bac4f430:D9: con una venta en efectivo en el corte que todavía no sube, el [] del servidor no es «No hubo cobros». */
    @Test
    fun `con efectivo en el corte una lista vacia del server no dice que no hubo cobros`() {
        val t = papel(tenders = emptyList())
        assertFalse(t.contains("No hubo cobros en este corte"))
        assertTrue(t.contains("No se pudo consultar el desglose"))
        assertTrue(t.contains("(EFECTIVO)"))
    }

    // MARK: - Higiene del ticket

    @Test
    fun `el ticket corta el papel al final`() {
        // Sin el corte, el siguiente ticket sale pegado al anterior y el cajero
        // termina rasgándolo a mano sobre el mostrador.
        val bytes = CorteTicketBuilder.build(
            session = cerrada,
            events = eventos,
            tenders = tenders,
            venueName = "Restaurante El Atole",
            paperWidth = PaperWidth.MM80,
            isPartial = false,
        )
        val cut = byteArrayOf(0x1D, 0x56)
        val hasCut = bytes.toList().windowed(2).any { it[0] == cut[0] && it[1] == cut[1] }
        assertTrue("debe llevar el comando de corte", hasCut)
    }

    @Test
    fun `los acentos viajan en el juego de caracteres de la impresora`() {
        // La app manda Latin-1 con la página de códigos 16; si alguien cambiara el
        // encoding, "Tarjeta de crédito" saldría como "Tarjeta de crÃ©dito".
        val bytes = CorteTicketBuilder.build(
            session = cerrada,
            events = eventos,
            tenders = tenders,
            venueName = "Café Ñandú",
            paperWidth = PaperWidth.MM80,
            isPartial = false,
        )
        val texto = String(bytes, Charsets.ISO_8859_1)
        assertTrue("el nombre del local conserva sus acentos", texto.contains("Café Ñandú"))
    }

    /**
     * El corte salió EN BLANCO en la D3 la primera vez que se imprimió de verdad.
     *
     * La integrada de Sunmi arranca en multibyte (GB18030) y se traga los bytes
     * Latin-1 sin pintar nada — ni siquiera corta el papel. Hay que mandarle
     * `FS .` (0x1C 0x2E) ANTES de escribir. El resto de la app ya lo hacía vía
     * `escposFor`; este builder lo perdió al construir el printer por su cuenta,
     * y como el papel avanza igual, el fallo se ve como "imprimió, pero vacío".
     */
    @Test
    fun `para la impresora integrada el ticket empieza pasandola a un solo byte`() {
        val bytes = CorteTicketBuilder.build(
            session = cerrada,
            events = eventos,
            tenders = tenders,
            venueName = "Restaurante El Atole",
            paperWidth = PaperWidth.MM80,
            isPartial = false,
            switchToSingleByteFirst = true,
        )
        val fsDot = bytes.toList().windowed(2).indexOfFirst { it[0] == 0x1C.toByte() && it[1] == 0x2E.toByte() }
        assertTrue("debe mandar FS . para salir de multibyte", fsDot >= 0)
        assertTrue("y debe ir al principio, antes del texto", fsDot < 16)
    }

    @Test
    fun `una impresora de red no recibe el cambio a un solo byte`() {
        // Las Epson de red y Bluetooth ya están en single-byte; mandarles FS . es
        // ruido que algunas interpretan como datos.
        val bytes = CorteTicketBuilder.build(
            session = cerrada,
            events = eventos,
            tenders = tenders,
            venueName = "Restaurante El Atole",
            paperWidth = PaperWidth.MM80,
            isPartial = false,
            switchToSingleByteFirst = false,
        )
        val fsDot = bytes.toList().windowed(2).any { it[0] == 0x1C.toByte() && it[1] == 0x2E.toByte() }
        assertFalse("no debe mandarlo", fsDot)
    }

    // MARK: - Propinas

    /**
     * La propina NO es dinero del negocio: se le entrega al mesero. Antes iba
     * sumada dentro de cada método sin distinguirse, así que el corte decía
     * "Efectivo $50.00" sin avisar que $3.00 de ahí hay que sacarlos del cajón.
     * Es justo lo que el Corte Z de SoftRestaurant separa.
     */
    @Test
    fun `el corte separa las propinas por metodo y su total`() {
        val t = papel()
        assertTrue("debe existir la sección", t.contains("PROPINAS"))
        assertTrue("y su total", t.contains("Total propinas"))
        // 300 + 1500 + 200 = 2000 → $20.00
        assertTrue("el total suma las tres", t.contains("$20.00"))
    }

    /**
     * El dato que evita el descuadre: de lo que hay en el cajón, cuánto le toca al
     * mesero. Sin esto el cajero paga las propinas y su corte sale con faltante.
     */
    @Test
    fun `avisa cuanta propina esta en el cajon y que se reparte al cerrar`() {
        val t = papel()
        assertTrue("dice cuánto es en efectivo", t.contains("están en el cajón"))
        assertTrue("dice que le toca al personal", t.contains("le tocan al personal"))
        // 🔴 NO debe pedir un egreso: el arqueo se cuenta ANTES de repartir, así que la
        // propina tiene que seguir en el cajón para que cuadre (el efectivo esperado del
        // server ya la incluye). Pedir el egreso inducía justo el descuadre que evita.
        assertFalse("no pide registrar un egreso", t.contains("egreso"))
    }

    @Test
    fun `sin propinas no se imprime la seccion`() {
        // Un negocio que no cobra propina no debe cargar con una sección vacía.
        val sinPropina = tenders.map { it.copy(tipsCents = 0) }
        val t = papel(tenders = sinPropina)
        assertFalse(t.contains("PROPINAS"))
        assertFalse(t.contains("Total propinas"))
    }

    /**
     * El total de cada método sigue incluyendo su propina: es lo que entró por ahí
     * y, en efectivo, lo que está FÍSICAMENTE en el cajón. Restarlo del desglose
     * descuadraría el arqueo contra el dinero real.
     */
    @Test
    fun `el total por metodo sigue incluyendo la propina`() {
        val t = papel()
        assertTrue("efectivo con propina incluida", t.contains("$50.00"))
        assertTrue("crédito con propina incluida", t.contains("$120.00"))
    }

    /**
     * Los reembolsos en efectivo van APARTE de los demás egresos.
     *
     * Como en Square, cuyo arqueo lleva "Reembolsos en efectivo" como línea
     * propia. Mezclarlos con los pagos a proveedores o el retiro de propinas
     * impide saber cuánto se devolvió — que es justo lo que el dueño revisa
     * cuando el cajón sale corto.
     */
    @Test
    fun `los reembolsos en efectivo no se mezclan con los demas egresos`() {
        val conReembolso = eventos + listOf(
            CashDrawerEventEntity(
                id = "e-refund",
                sessionId = "s1",
                venueId = "v1",
                type = CashDrawerEventType.PAY_OUT.name,
                amountCents = 2_500,
                note = "${CorteTicketBuilder.PREFIJO_REEMBOLSO} Producto defectuoso",
                staffId = "st1",
                staffName = "Main Owner",
                createdAt = 1_785_005_000,
            ),
        )
        val t = papel(events = conReembolso)

        assertTrue("debe existir su propio renglón", t.contains("Reembolsos en efectivo"))
        assertTrue("con su importe", t.contains("$25.00"))
        // El retiro de $10.00 de los eventos base sigue en "Retiros de efectivo", sin el reembolso.
        assertTrue("los otros retiros siguen aparte", t.contains("Retiros de efectivo"))
    }

    @Test
    fun `sin reembolsos no se imprime el renglon`() {
        // Un renglón en $0.00 sólo alarga el ticket y hace dudar al cajero.
        assertFalse(papel().contains("Reembolsos en efectivo"))
    }

    /**
     * Separar los reembolsos NO puede alterar el efectivo esperado.
     *
     * Es la trampa de este cambio: si el esperado resta los egresos YA sin los
     * reembolsos, sube por el importe de las devoluciones y el corte acusa un
     * faltante que no existe. El dinero devuelto salió del cajón igual —
     * separarlo es sólo para presentarlo aparte.
     */
    @Test
    fun `el efectivo esperado NO cambia por separar los reembolsos`() {
        val reembolso = CashDrawerEventEntity(
            id = "e-refund",
            sessionId = "s1",
            venueId = "v1",
            type = CashDrawerEventType.PAY_OUT.name,
            amountCents = 2_500,
            note = "${CorteTicketBuilder.PREFIJO_REEMBOLSO} Producto defectuoso",
            staffId = "st1",
            staffName = "Main Owner",
            createdAt = 1_785_005_000,
        )
        // El MISMO importe, una vez como reembolso y otra como egreso normal:
        // el esperado tiene que salir idéntico en los dos casos.
        val comoEgresoNormal = reembolso.copy(id = "e-plain", note = "Pago a proveedor")

        val conReembolso = papel(events = eventos + reembolso)
        val conEgreso = papel(events = eventos + comoEgresoNormal)

        val esperadoA = Regex("Efectivo esperado\\s+\\\$([\\d,.]+)").find(conReembolso)?.groupValues?.get(1)
        val esperadoB = Regex("Efectivo esperado\\s+\\\$([\\d,.]+)").find(conEgreso)?.groupValues?.get(1)

        assertNotNull("el ticket debe traer el efectivo esperado", esperadoA)
        assertEquals("separar el reembolso cambió el esperado", esperadoB, esperadoA)
    }

    // MARK: - El alcance de cada número se dice

    /**
     * 🔴 El cajón sólo conoce las ventas en EFECTIVO, así que el conteo y el
     * promedio son de efectivo — pero "Ventas netas" incluye tarjeta cuando
     * el server manda el desglose. Sin etiquetarlo, las tres filas se leen como
     * un bloque coherente y no lo son: un gerente deduce un ticket promedio que
     * no corresponde a nada. Mismos textos en avoqado-ios (CortePrinter.swift).
     */
    @Test
    fun `con desglose del server el conteo y el promedio se marcan como de efectivo`() {
        val t = papel(tenders = tenders)

        // «Netas»: el desglose del server ya resta los reembolsos. Con «totales», una caja con
        // $138 vendidos y $138 devueltos decía «Ventas totales $0.00» junto a «Ticket promedio
        // en efectivo $69.00» (D3, 29-sep) y nadie entendía de dónde salía el promedio.
        assertTrue("el total es de todos los métodos, ya sin reembolsos", t.contains("Ventas netas"))
        assertFalse("ya no dice «totales»", t.contains("Ventas totales"))
        assertTrue("el conteo debe decir que es sólo de efectivo", t.contains("Transacciones en efectivo"))
        assertTrue("el promedio debe decir que es sólo de efectivo", t.contains("Ticket promedio en efectivo"))
    }

    /** Sin desglose TODO es efectivo (el encabezado ya lo dice): sin repetirlo. */
    @Test
    fun `sin desglose las etiquetas se quedan cortas`() {
        val t = papel(tenders = null)

        assertTrue(t.contains("RESUMEN DE VENTAS (EFECTIVO)"))
        assertFalse("no hay que repetir 'en efectivo' en cada fila", t.contains("Transacciones en efectivo"))
        assertFalse(t.contains("Ticket promedio en efectivo"))
    }

    /** El promedio se calcula sobre EFECTIVO, nunca sobre el total mezclado. */
    @Test
    fun `el ticket promedio sale de las ventas en efectivo`() {
        // eventos trae 2 CASH_SALE ($30.00 + $20.00 = $50.00) con $3.00 de propina en efectivo
        // dentro (tender CASH) → promedio ($50.00 − $3.00) / 2 = $23.50. La propina es del
        // personal, no venta (regla 6). Con el total mezclado ($208.00 de tenders) habría dado $104.00.
        val t = papel(tenders = tenders)

        val promedio = Regex("Ticket promedio en efectivo\\s+\\\$([\\d,.]+)").find(t)?.groupValues?.get(1)
        assertEquals("el promedio debe ser efectivo sin propina / transacciones", "23.50", promedio)
    }

    // MARK: - La propina no es venta (regla 6 de product-decisions)

    /**
     * «Ventas netas» sumaba los totales del desglose, que traen la propina adentro: el corte de
     * Windows del 3-oct decía «Ventas netas $113» con $105 vendidos y $8 de propina. La propina es
     * del personal (criterio SAT 30/IVA/N): va en su sección, no en la venta.
     */
    @Test
    fun `ventas netas no incluye la propina`() {
        // tenders: 50 + 120 + 30 + 8 = $208.00 cobrado, de los que $20.00 son propina → $188.00.
        val t = papel(tenders = tenders)

        val netas = Regex("Ventas netas\\s+\\\$([\\d,.]+)").find(t)?.groupValues?.get(1)
        assertEquals("188.00", netas)
        assertEquals(18_800, CorteTicketBuilder.ventasNetasCents(tenders))
    }

    @Test
    fun `el desglose por metodo sigue siendo lo cobrado con propina`() {
        // Es lo que hay físicamente por método; la sección de propinas dice cuánto es del personal.
        val t = papel(tenders = tenders)
        assertTrue(Regex("Tarjeta de cr\\S+dito\\s+\\\$120\\.00").containsMatchIn(t))
    }

    @Test
    fun `sin desglose el promedio no puede descontar propinas que no conoce`() {
        assertEquals(2_500, CorteTicketBuilder.ticketPromedioEfectivoCents(5_000, 2, tenders = null))
        assertEquals(0, CorteTicketBuilder.ticketPromedioEfectivoCents(5_000, 0, tenders = tenders))
        // Propina NETA negativa (reembolso de una propina anterior): no infla el promedio.
        assertEquals(10_000, CorteTicketBuilder.ticketPromedioEfectivoCents(10_000, 1, listOf(CashDrawerRepository.TenderRow("CASH", 8_000, tipsCents = -2_000))))
        // Nunca negativo, aunque el server reporte más propina que lo que vio el cajón.
        assertEquals(0, CorteTicketBuilder.ticketPromedioEfectivoCents(100, 1, listOf(CashDrawerRepository.TenderRow("CASH", 100, tipsCents = 500))))
    }

    // MARK: - Conteo ciego sin fugas

    /**
     * 🔴 El corte PARCIAL de quien no tiene `cash-drawer:view-expected` escondía el esperado
     * pero imprimía «Efectivo $50.00» en el desglose y el ticket promedio en efectivo
     * (promedio × transacciones = ventas en efectivo): con el fondo y los ingresos/egresos a la
     * vista, el esperado se reconstruye en una suma. Full-testing de Windows, 3-oct.
     */
    @Test
    fun `el corte parcial ciego no deja reconstruir el esperado`() {
        val t = papel(session = abierta, isPartial = true, showExpected = false)

        assertFalse("el efectivo del desglose", t.contains("\$50.00"))
        assertFalse("ni sin la propina", t.contains("\$47.00"))
        assertFalse("el promedio × transacciones da las ventas", t.contains("Ticket promedio"))
        assertFalse(t.contains("Ventas netas"))
        assertFalse(t.contains("Ventas en efectivo"))
        assertTrue("apagado se explica", t.contains(CorteTicketBuilder.OCULTO_CIEGO))
        assertTrue("las tarjetas no revelan el cajón", t.contains("\$120.00"))
        // Un tipo de pago propio puede contar como efectivo del cajón (vales): lo que no es
        // tarjeta también se esconde.
        assertFalse("transferencia/otros pueden ser efectivo del cajón", t.contains("\$8.00"))
    }

    @Test
    fun `el corte parcial ciego sin desglose tampoco imprime el efectivo`() {
        val t = papel(session = abierta, tenders = null, isPartial = true, showExpected = false)
        assertFalse(t.contains("\$50.00"))
        assertTrue(t.contains(CorteTicketBuilder.OCULTO_CIEGO))
    }

    @Test
    fun `con permiso el corte parcial sí muestra el efectivo`() {
        val t = papel(session = abierta, isPartial = true, showExpected = true)
        assertTrue(t.contains("\$50.00"))
        assertTrue(t.contains("Ticket promedio en efectivo"))
    }

    @Test
    fun `al cerrar la caja el corte siempre muestra el efectivo`() {
        val t = papel(isPartial = false, showExpected = false)
        assertTrue(t.contains("\$50.00"))
    }

    /** Movimientos de la caja abierta: el importe de cada venta es el esperado en partes; entradas y retiros ya están en sus tarjetas. */
    @Test
    fun `en conteo ciego sólo las ventas en efectivo salen sin importe`() {
        val ocultos = eventos.filter { CorteTicketBuilder.importeOculto(it, puedeVerEsperado = false) }
        assertEquals(listOf(CashDrawerEventType.CASH_SALE.name, CashDrawerEventType.CASH_SALE.name), ocultos.map { it.type })
        assertTrue(eventos.none { CorteTicketBuilder.importeOculto(it, puedeVerEsperado = true) })
    }

    // MARK: - Vales sin cobrar (hz:ddfcd1d0:D2)

    private fun vale(
        code: String,
        area: String,
        cents: Int,
        // 15:04 UTC = 09:04 en la zona por defecto de las pruebas (America/Mexico_City).
        issuedAt: String = "2026-12-01T15:04:00.000Z",
        quien: String? = "Rosa Pérez",
        aparato: String? = "PC Cremería",
        status: String = "ISSUED",
    ) = UnpaidAreaTicket(code, area, cents, issuedAt, quien, aparato, status)

    private val tresVales = UnpaidAreaTickets(
        count = 3,
        totalCents = 41_060,
        tickets = listOf(
            vale("9100000017", "Cremería", 18_550),
            vale("9100000024", "Cremería", 4_010, issuedAt = "2026-12-01T16:30:00.000Z", quien = null, status = "EXPIRED"),
            vale("9200000031", "Panadería", 18_500, quien = "Luis", status = "CLAIMED"),
        ),
    )

    /** Los renglones de la sección de vales, del título al final del papel, sin los comandos de la impresora (negritas, corte). */
    private fun seccionDeVales(t: String): List<String> =
        t.substring(t.indexOf("VALES SIN COBRAR"))
            .replace(Regex("[\\u001b\\u001d][EaVd!][\\u0000-\\u00ff]"), "")
            .lines().map { it.trimEnd() }.filter { it.isNotBlank() }

    /**
     * Sin el dato (negocio sin vales por área, sin conexión, o el corte de una caja de otro día) la sección NO sale: un
     * «Sin vales por cobrar» que nadie consultó sería una prueba falsa en el papel que se archiva.
     */
    @Test
    fun `P1 sin el dato de vales el corte no trae la seccion`() {
        assertFalse(papel().contains("VALES SIN COBRAR"))
        assertFalse(papel(session = abierta, isPartial = true).contains("VALES SIN COBRAR"))
    }

    @Test
    fun `un negocio con vales y ninguno pendiente lo dice en el papel`() {
        val t = papel(valesSinCobrar = UnpaidAreaTickets())
        assertTrue(t.contains("VALES SIN COBRAR (01/12/2026)"))
        assertTrue(t.contains("Sin vales por cobrar."))
        assertFalse("sin pendientes no hay a dónde mandar al gerente", t.contains("Revisa en cada"))
    }

    @Test
    fun `P1 el corte lista cada vale sin cobrar por area, con hora, codigo, total y quien lo emitio`() {
        val s = seccionDeVales(papel(valesSinCobrar = tresVales))
        assertEquals("VALES SIN COBRAR (01/12/2026)", s[0])
        assertEquals("3 vales sin cobrar", s[1])
        assertTrue("la suma de lo que no se cobró", s[2].startsWith("Total") && s[2].endsWith("\$410.60"))
        // Un área, sus vales; luego la siguiente: el gerente camina área por área.
        assertEquals("Cremería", s[3])
        assertTrue(s[4].startsWith("09:04 9100000017") && s[4].endsWith("\$185.50"))
        assertEquals("  Rosa Pérez", s[5])
        assertTrue(s[6].startsWith("10:30 9100000024") && s[6].endsWith("\$40.10"))
        assertEquals("sin empleado se nombra el aparato; vencido se dice", "  PC Cremería (vencido)", s[7])
        assertEquals("Panadería", s[8])
        assertTrue(s[9].startsWith("09:04 9200000031") && s[9].endsWith("\$185.00"))
        assertEquals("una caja lo tiene a medio cobro: se va a la caja, no al área", "  Luis (en cobro en caja)", s[10])
        assertTrue("y qué hacer con la lista", s.drop(11).joinToString(" ").contains("Revisa en cada área si el producto sigue ahí."))
    }

    @Test
    fun `P1 el corte parcial tambien lleva los vales sin cobrar`() {
        val t = papel(session = abierta, isPartial = true, valesSinCobrar = tresVales)
        assertTrue(t.contains("VALES SIN COBRAR (01/12/2026)"))
        assertTrue(t.contains("9100000017"))
    }

    /**
     * Una caja que abrió el lunes y cierra el martes a las 00:05 lleva en el encabezado la fecha del lunes, y sus vales son
     * los del martes. «(HOY)» en un papel que se archiva no dice cuál de los dos: el título lleva la fecha de los vales.
     */
    @Test
    fun `P1 el titulo de la seccion lleva la fecha del dia de los vales, no la palabra hoy`() {
        val lunesEnLaNoche = java.time.Instant.parse("2026-12-01T04:00:00.000Z").toEpochMilli() // lunes 30-nov, 22:00 local
        val martesDeMadrugada = java.time.Instant.parse("2026-12-01T06:05:00.000Z").toEpochMilli() // martes 1-dic, 00:05 local
        val cruzaMedianoche = cerrada.copy(openedAt = lunesEnLaNoche, closedAt = martesDeMadrugada)

        for (parcial in listOf(false, true)) {
            val t = papel(
                session = if (parcial) cruzaMedianoche.copy(closedAt = null, actualAmountCents = null) else cruzaMedianoche,
                isPartial = parcial,
                valesSinCobrar = tresVales,
                diaDeLosVales = "2026-12-01T06:00:00.000Z",
            )
            assertTrue("el encabezado es del día en que abrió la caja", t.contains("30 nov"))
            assertTrue("los vales dicen de qué día son", t.contains("VALES SIN COBRAR (01/12/2026)"))
            assertFalse(t.contains("(HOY)"))
        }
    }

    @Test
    fun `el titulo con fecha cabe en el papel de 58 mm y una fecha ilegible deja el titulo sin fecha`() {
        val s = seccionDeVales(papel(valesSinCobrar = tresVales, paperWidth = PaperWidth.MM58))
        assertEquals("VALES SIN COBRAR (01/12/2026)", s[0])
        assertTrue(s[0].length <= 32)
        assertEquals("VALES SIN COBRAR", seccionDeVales(papel(valesSinCobrar = tresVales, diaDeLosVales = "no-es-fecha"))[0])
    }

    /** «En cobro en caja» no se pierde ni se corta: si no cabe con el nombre entero se usa la forma corta. */
    @Test
    fun `P1 en 58 mm un vale en cobro con nombre largo dice en caja, y con nombre corto en cobro en caja`() {
        fun quienDe(nombre: String?) = seccionDeVales(
            papel(
                valesSinCobrar = UnpaidAreaTickets(1, 100, listOf(vale("9100000017", "Cremería", 100, quien = nombre, aparato = null, status = "CLAIMED"))),
                paperWidth = PaperWidth.MM58,
            ),
        )[5]
        assertEquals("  Rosa Pérez (en cobro en caja)", quienDe("Rosa Pérez"))
        assertEquals("  María Fernanda López (en caja)", quienDe("María Fernanda López"))
        assertEquals("  María de los Ángeles (en caja)", quienDe("María de los Ángeles Fernández de la Garza"))
        assertEquals("  (en cobro en caja)", quienDe(null))
    }

    @Test
    fun `P1 si el servidor acoto la lista el papel dice cuantos no se detallan`() {
        val t = papel(valesSinCobrar = tresVales.copy(count = 140, totalCents = 2_100_000))
        assertTrue(t.contains("140 vales sin cobrar"))
        assertTrue(t.contains("\$21,000.00"))
        assertTrue(t.contains("y 137 más sin detallar"))
    }

    @Test
    fun `un solo vale va en singular y sin empleado ni aparato no inventa a nadie`() {
        val uno = UnpaidAreaTickets(1, 18_550, listOf(vale("9100000017", "Cremería", 18_550, quien = null, aparato = null)))
        val s = seccionDeVales(papel(valesSinCobrar = uno))
        assertEquals("1 vale sin cobrar", s[1])
        assertTrue(s[4].startsWith("09:04 9100000017"))
        assertTrue("sin renglón de «quién»: lo que sigue ya es la instrucción", s[5].startsWith("Revisa"))
    }

    /** El papel de 58 mm no parte renglones: lo que pasa de 32 caracteres se corta o se encima según la impresora. */
    @Test
    fun `P1 en papel de 58 mm ningun renglon de la seccion de vales pasa de 32 caracteres`() {
        val largos = UnpaidAreaTickets(
            count = 1_240,
            totalCents = 123_456_789,
            tickets = listOf(
                vale(
                    "9100000017",
                    "Cremería y quesos finos de la casa del centro",
                    99_999_999,
                    quien = "María de los Ángeles Fernández de la Garza",
                    status = "EXPIRED",
                ),
            ),
        )
        val s = seccionDeVales(papel(valesSinCobrar = largos, paperWidth = PaperWidth.MM58))
        assertTrue("la sección salió", s.size > 5)
        s.forEach { assertTrue("«$it» mide ${it.length}", it.length <= 32) }
        assertTrue("el vencido no se pierde por un nombre largo", s.any { it.endsWith("(vencido)") })
    }

    // MARK: - Cierre con fondo para mañana (hz:38821b26:D6)

    private val conFondo = cerrada.copy(
        actualAmountCents = 350_050,
        closingNote = CierreConFondo.notaDelCierre(null, CuentaDelCierre(350_050, 100_000)),
    )
    private val propinaEnEfectivo = listOf(CashDrawerRepository.TenderRow("CASH", 60_000, tipsCents = 50_000))

    private fun renglon(t: String, etiqueta: String): String =
        t.lines().first { it.contains(etiqueta) }.trimEnd()

    @Test
    fun `corte con fondo registra fondo y retiro sin ordenes`() {
        val t = papel(session = conFondo)
        assertTrue(renglon(t, "Fondo para mañana").endsWith("\$1,000.00"))
        assertTrue(renglon(t, "Retiro calculado").endsWith("\$2,500.50"))
        assertFalse(t.contains("Retira"))
        assertFalse(t.contains("Entrega"))
    }

    @Test
    fun `conteo corregido despues conserva el calculo`() {
        val t = papel(session = conFondo.copy(actualAmountCents = 360_050))
        assertTrue(renglon(t, "Retiro calculado").endsWith("\$2,500.50"))
    }

    @Test
    fun `corte con fondo deja el texto de propinas de hoy`() {
        val con = papel(session = conFondo, tenders = propinaEnEfectivo)
        val sin = papel(session = cerrada, tenders = propinaEnEfectivo)
        listOf("están en el cajón", "le tocan al personal").forEach {
            assertTrue(it, con.contains(it))
            assertTrue(it, sin.contains(it))
        }
    }

    @Test
    fun `corte sin fondo no cambia`() {
        val t = papel(session = cerrada.copy(closingNote = "cambio de turno"), tenders = propinaEnEfectivo)
        assertFalse(t.contains("Fondo para mañana"))
        assertFalse(t.contains("Retiro calculado"))
        assertTrue(t.contains("le tocan al personal"))
    }

    @Test
    fun `corte parcial no habla de fondo`() {
        val t = papel(session = conFondo.copy(closedAt = null), isPartial = true)
        assertFalse(t.contains("Fondo para mañana"))
    }
}
