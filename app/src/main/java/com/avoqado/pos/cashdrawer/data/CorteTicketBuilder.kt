package com.avoqado.pos.cashdrawer.data

import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.presentation.tenderLabel
import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.receiptlayout.ReceiptText

/**
 * Arma el ticket ESC/POS del corte de caja.
 *
 * Vive fuera del ViewModel porque hay DOS cosas que lo imprimen —el corte
 * definitivo al cerrar la caja y el corte parcial con la caja abierta— y porque
 * así se puede probar lo que realmente sale en el papel sin una impresora
 * enfrente. Es lo único que quedó sin verificar en hardware.
 *
 * Espejo de `CortePrinter` en iOS.
 */
object CorteTicketBuilder {

    /**
     * Prefijo con el que llega la nota del egreso de un reembolso.
     *
     * 🔴 Ya NO lo escribe esta app: desde el 2026-08-16 lo escribe el SERVIDOR
     * (`DRAWER_REFUND_NOTE_PREFIX` en `avoqado-server/src/services/shared/
     * cashDrawerPosting.ts`), y el evento baja por `syncFromApi()`. Es un contrato
     * entre repos: si allá cambia la cadena, aquí el dinero sí sale del cajón pero
     * el ticket lo cuenta como un retiro a mano y el dueño no puede explicar el
     * hueco. Mismo valor en iOS.
     */
    const val PREFIJO_REEMBOLSO = "Reembolso:"

    /**
     * Mismo texto en pantalla ([AVISO_SIN_CONFIRMAR]) y en iOS (`CortePrinter.swift`, ficha en el recetario).
     * D2 (ensayo 16-nov, `hz:033d44ca:D9`): en un restaurante el efectivo de las OTRAS tablets cae en la misma caja; sin internet
     * este aparato no lo conoce y el corte decía «Sobrante $410.00» (el servidor cerró en $0.00). El aviso lo nombra primero.
     */
    const val AVISO_SIN_CONFIRMAR =
        "Sin conexión: este corte sólo cuenta lo cobrado en este aparato. Falta el efectivo que cobraron otros aparatos, " +
            "la terminal o el dashboard, así que la diferencia todavía no es real. Al volver la conexión se calcula sola: " +
            "vuelve a abrirlo entonces."

    /** La versión del papel: renglones cortos (≤ 32, el papel de 58 mm), sin depender de cómo parta el texto la impresora. */
    val TICKET_SIN_CONFIRMAR = listOf(
        "SIN CONEXIÓN: sólo cuenta lo",
        "cobrado en este aparato. Falta",
        "lo de otros aparatos, la",
        "terminal o el dashboard: la",
        "diferencia todavía no es real.",
        "Reimprímelo con conexión.",
    )

    /**
     * hz:ae1ef5f1:D6: el SERVIDOR contestó que NO al cierre. Con internet: ese conteo ya no se va a calcular, así que no se dice
     * «sin conexión». La caja no vuelve a salir abierta mientras el rechazado esté en la cola: primero «Ya lo vi».
     */
    const val AVISO_CIERRE_RECHAZADO =
        "El servidor no aceptó este cierre: la caja sigue abierta. Regresa a Caja, toca «Ya lo vi» y, cuando salga abierta, " +
            "ciérrala otra vez."

    val TICKET_CIERRE_RECHAZADO = listOf(
        "EL SERVIDOR NO ACEPTÓ ESTE",
        "CIERRE: la caja sigue abierta.",
        "Regresa a Caja, toca \"Ya lo vi\"",
        "y, cuando salga abierta,",
        "ciérrala otra vez.",
    )

    /**
     * hz:ae1ef5f1:D7: se abrió y se cerró sin internet con otra caja ya abierta. No se pide nada: ese corte no va a llegar al SERVIDOR.
     * Tampoco enseña ventas, efectivo esperado ni diferencia: al volver la red sus ventas pasan a la otra caja.
     * «Van» y no «cuentan»: si el otro ya cerró, le llegan después de su corte (auditoría r2 #2).
     */
    const val AVISO_CAJA_NO_REGISTRADA =
        "Esta caja nunca quedó registrada: el negocio ya tenía otra abierta, y ahí van sus ventas en efectivo. Este corte sólo está en este aparato."

    /** Lo mismo en la tarjeta del Historial, donde iría la diferencia. */
    const val CAJA_NO_REGISTRADA = "Nunca quedó registrada"

    val TICKET_CAJA_NO_REGISTRADA = listOf(
        "ESTA CAJA NUNCA QUEDÓ",
        "REGISTRADA: el negocio ya tenía",
        "otra abierta, y ahí van sus",
        "ventas en efectivo. Este corte",
        "sólo está en este aparato.",
    )

    /**
     * D2: cómo se nombra la diferencia del conteo. Sin confirmar con el servidor no se acusa «Sobrante» ni «Faltante» (faltan los
     * cobros de otros aparatos): es una «Diferencia por confirmar», con su signo. En el papel, [ETIQUETA_POR_CONFIRMAR_TICKET].
     */
    fun etiquetaDeDiferencia(diffCents: Int, sinConfirmar: Boolean): String = when {
        diffCents == 0 -> "Diferencia"
        sinConfirmar -> "Diferencia por confirmar"
        diffCents > 0 -> "Sobrante"
        else -> "Faltante"
    }

    /**
     * Una caja CERRADA sin conteo (hz:de3ca3e4:D1): se dice esto en vez de «Conteo real $0.00» y NO se calcula sobrante ni faltante,
     * que sería un descuadre inventado. [SIN_CONTEO_CERRO_OTRO] sólo si la marca durable dice que la cerró otro aparato; un cierre
     * automático u otra caja sin conteo dice [SIN_CONTEO] (Codex t14 r2 #7).
     */
    const val SIN_CONTEO = "Sin conteo"
    const val SIN_CONTEO_CERRO_OTRO = "Sin conteo: la cerró otro aparato"

    fun textoSinConteo(laCerroOtroAparato: Boolean): String = if (laCerroOtroAparato) SIN_CONTEO_CERRO_OTRO else SIN_CONTEO

    /**
     * Codex llave r3 #6: la caja que este aparato contó y otro cerró ya trae el corte OFICIAL (del historial). Se enseña ese conteo,
     * que es la verdad, y debajo esta línea, para que la cajera sepa que el suyo se descartó.
     */
    fun conteoNoGuardado(seCerroSola: Boolean): String =
        if (seCerroSola) "Tu conteo no se guardó: se cerró sola." else "Tu conteo no se guardó: la cerró otro aparato."

    /** Cerrada y sin conteo: ver [SIN_CONTEO]. */
    fun sinConteo(session: CashDrawerSessionEntity): Boolean = session.closedAt != null && session.actualAmountCents == null

    /** La etiqueta corta del papel: cabe en dos columnas de 58 mm con el importe. */
    const val ETIQUETA_POR_CONFIRMAR_TICKET = "Dif. por confirmar"


    /** Lo que el corte dice bajo los métodos escondidos cuando el conteo es ciego. */
    const val OCULTO_CIEGO = "Se revelan al cerrar la caja."

    /**
     * Conteo ciego: qué métodos del desglose se esconden. Sólo las TARJETAS se ven: nunca pasan
     * por el cajón. Un tipo de pago propio puede contar como efectivo físico
     * (`countsAsPhysicalCash`, p. ej. vales de despensa) y llega con método `OTHER` u otro; el
     * desglose no dice cuál, así que se esconde todo lo que no sea tarjeta (Codex, 4-oct).
     */
    fun ocultoEnCiego(method: String): Boolean = method != "CREDIT_CARD" && method != "DEBIT_CARD"

    // MARK: - hz:80ad6cb1:D1 · «Corte que cuadra con el banco» (las tres partes, LAS MISMAS en pantalla y en papel)

    const val LO_DEPOSITA_AVOQADO = "Lo deposita Avoqado"
    const val OTRAS_FORMAS_DE_PAGO = "Otras formas de pago"
    /** Lo de la terminal y en línea es lo COBRADO: el depósito llega sin las comisiones (el neto, en «Depósitos» del panel). */
    const val ANTES_DE_COMISIONES = "Antes de comisiones"

    /** Una parte del corte. [titulo] `null` = sus renglones van sin encabezado (el efectivo, como hoy). */
    data class ParteDelCorte(val titulo: String?, val renglones: List<CashDrawerRepository.RenglonPorOrigen>) {
        val nombre: String get() = titulo ?: renglones.first().etiqueta
    }

    /**
     * Las partes del corte, en orden, si el desglose las trae ([CashDrawerRepository.Desglose.porOrigen]); `null` = el corte sale
     * por método, como hoy. Una sección que la app no conoce va en «Otras formas de pago».
     */
    fun partesDelCorte(tenders: List<CashDrawerRepository.TenderRow>?): List<ParteDelCorte>? {
        val porOrigen = (tenders as? CashDrawerRepository.Desglose)?.porOrigen?.takeIf { it.isNotEmpty() } ?: return null
        val (efectivo, resto) = porOrigen.partition { it.seccion == "EFECTIVO" }
        val (avoqado, otras) = resto.partition { it.seccion == "AVOQADO" }
        return listOf(ParteDelCorte(null, efectivo), ParteDelCorte(LO_DEPOSITA_AVOQADO, avoqado), ParteDelCorte(OTRAS_FORMAS_DE_PAGO, otras))
            .filter { it.renglones.isNotEmpty() }
    }

    /**
     * En el conteo ciego, ¿se esconde también lo que esconden las tres partes (propinas de lo que no es tarjeta, «Total propinas» y lo
     * que está en el cajón)? Sí con las partes y sí con el corte prendido que salió por método (Codex r8 #1); apagado, como hoy.
     */
    fun escondeComoTresPartes(tenders: List<CashDrawerRepository.TenderRow>?, partes: List<ParteDelCorte>?): Boolean =
        partes != null || (tenders as? CashDrawerRepository.Desglose)?.prendido == true

    /** Un renglón de «Propinas». [oculta]: conteo ciego, va sin importe. */
    data class PropinaDelCorte(val nombre: String, val cents: Int, val oculta: Boolean = false)

    /**
     * Sin [partes], los renglones de hoy tal cual (uno por método). Con ellas, uno por parte, y en el conteo ciego se esconde la de una
     * parte que trae propina en un renglón que se esconde ([ocultoEnCiego]).
     */
    fun propinasDelCorte(
        tenders: List<CashDrawerRepository.TenderRow>?,
        partes: List<ParteDelCorte>?,
        ciego: Boolean,
    ): List<PropinaDelCorte> =
        partes?.mapNotNull { parte ->
            val cents = parte.renglones.sumOf { it.tipsCents }
            // Codex r7 #9: una propina y su devolución suman 0 pero la parte sí tuvo propinas; se queda su renglón, como el de hoy.
            if (parte.renglones.none { it.tipsCents != 0 }) null else PropinaDelCorte(
                parte.nombre, cents, oculta = ciego && parte.renglones.any { it.tipsCents != 0 && ocultoEnCiego(it.method) },
            )
        } ?: tenders.orEmpty().filter { it.tipsCents != 0 }.sortedByDescending { it.tipsCents }
            .map {
                val oculta = ciego && escondeComoTresPartes(tenders, null) && ocultoEnCiego(it.method)
                PropinaDelCorte(tenderLabel(it.method), it.tipsCents, oculta)
            }

    /**
     * «Ventas netas» = lo cobrado SIN propina. Los totales del desglose traen la propina adentro
     * (es lo que hay físicamente por método), pero la propina es del personal, no venta (regla 6
     * de product-decisions; SAT 30/IVA/N). El corte de Windows del 3-oct decía $113 con $105 vendidos.
     */
    fun ventasNetasCents(tenders: List<CashDrawerRepository.TenderRow>): Int =
        tenders.sumOf { it.totalCents - it.tipsCents }

    /**
     * Ticket promedio de las ventas en efectivo del cajón, sin la propina en efectivo cuando el
     * server la desglosa. Sin desglose no se conoce la propina: se queda lo cobrado.
     */
    fun ticketPromedioEfectivoCents(
        cashSalesCents: Int,
        txCount: Int,
        tenders: List<CashDrawerRepository.TenderRow>?,
    ): Int {
        if (txCount <= 0) return 0
        // `tipsCents` viene NETO de reembolsos (puede ser negativo) y las ventas del cajón son brutas:
        // restar una propina negativa inflaría el promedio. Sólo se descuenta propina positiva.
        val propinaEfectivo = (tenders?.firstOrNull { it.method == "CASH" }?.tipsCents ?: 0).coerceAtLeast(0)
        return ((cashSalesCents - propinaEfectivo) / txCount).coerceAtLeast(0)
    }

    /**
     * Con la caja ABIERTA y conteo ciego, el importe de cada venta en efectivo no se enseña: con él se arma el esperado (fondo +
     * ventas + ingresos − egresos), igual que con la tarjeta «Ventas». El renglón sí sale (hz:99e19f75:D28): escondido entero, tras
     * cobrar, reembolsar y volver a cobrar sólo se veía «-$450.00» y parecía que el cobro nuevo se había perdido.
     */
    fun importeOculto(event: CashDrawerEventEntity, puedeVerEsperado: Boolean): Boolean =
        !puedeVerEsperado && event.type == CashDrawerEventType.CASH_SALE.name

    /**
     * Las cifras del corte, LAS MISMAS en pantalla ([com.avoqado.pos.cashdrawer.presentation.DailyReportView]) y en el papel ([build]),
     * con y sin red (sin red salen de los eventos locales, que guardan su redondeo).
     *
     * 🔴 Redondeo de efectivo (27-nov): cada venta en efectivo trae su ajuste de caja ([CashDrawerEventEntity.roundingCents]). Las
     * «Ventas en efectivo» son la venta exacta (`amount − rounding`) y el «Redondeo de efectivo» va aparte; el ESPERADO sigue con el
     * dinero físico (fondo + lo que entró al cajón + ingresos − egresos), así que cuadra con el conteo.
     */
    data class Cifras(
        /** Lo que entró al cajón por ventas (con su redondeo): lo que suma el esperado. */
        val cajonPorVentasCents: Int,
        /** La venta exacta en efectivo (sin el redondeo). */
        val ventasEnEfectivoCents: Int,
        val redondeoCents: Int,
        val ingresosCents: Int,
        /** Los egresos que NO son reembolsos (se presentan aparte). */
        val egresosCents: Int,
        val reembolsosCents: Int,
        val esperadoCents: Int,
        val transacciones: Int,
        /** «Ventas netas» del desglose del servidor, o las ventas en efectivo exactas sin él. */
        val ventasCents: Int,
        val ticketPromedioCents: Int,
    )

    /**
     * hz:bac4f430:D9: el desglose que se puede creer, para la pantalla y el papel. Una lista VACÍA del servidor con una venta en
     * efectivo entre los movimientos DE ESTE corte (todavía no sube) no es «No hubo cobros»: cuenta como «no se pudo consultar».
     * Se mira la lista del corte, no todo lo guardado: la venta que quedó fuera de un corte ya firmado no lo contradice.
     */
    fun desgloseCreible(
        events: List<CashDrawerEventEntity>,
        tenders: List<CashDrawerRepository.TenderRow>?,
    ): List<CashDrawerRepository.TenderRow>? =
        tenders?.takeUnless { it.isEmpty() && events.any { e -> e.type == CashDrawerEventType.CASH_SALE.name } }

    fun cifras(
        session: CashDrawerSessionEntity,
        events: List<CashDrawerEventEntity>,
        tenders: List<CashDrawerRepository.TenderRow>?,
        /**
         * hz:de3ca3e4:D1 (plan v12 §1 y §5): el esperado que FIRMÓ el SERVIDOR ([LlegoDespues.esperadoFirmadoCents]). Con él, el corte
         * firmado no se recalcula con lo que haya en el aparato. `null` = sin firma del servidor: se calcula como siempre.
         */
        esperadoFirmadoCents: Int? = null,
    ): Cifras {
        fun deTipo(type: CashDrawerEventType) = events.filter { it.type == type.name }
        val ventas = deTipo(CashDrawerEventType.CASH_SALE)
        val cajon = ventas.sumOf { it.amountCents }
        val redondeo = ventas.sumOf { it.roundingCents }
        val ingresos = deTipo(CashDrawerEventType.PAY_IN).sumOf { it.amountCents }
        val egresosTodos = deTipo(CashDrawerEventType.PAY_OUT).sumOf { it.amountCents }
        // Los reembolsos en efectivo van APARTE de los demás egresos (ver [build]); el esperado resta TODOS.
        val reembolsos = deTipo(CashDrawerEventType.PAY_OUT).filter { it.note?.startsWith(PREFIJO_REEMBOLSO) == true }.sumOf { it.amountCents }
        val ventasEnEfectivo = cajon - redondeo
        val desglose = desgloseCreible(events, tenders)
        return Cifras(
            cajonPorVentasCents = cajon,
            ventasEnEfectivoCents = ventasEnEfectivo,
            redondeoCents = redondeo,
            ingresosCents = ingresos,
            egresosCents = egresosTodos - reembolsos,
            reembolsosCents = reembolsos,
            esperadoCents = esperadoFirmadoCents ?: (session.startingAmountCents + cajon + ingresos - egresosTodos),
            transacciones = ventas.size,
            ventasCents = if (desglose != null) ventasNetasCents(desglose) else ventasEnEfectivo,
            ticketPromedioCents = ticketPromedioEfectivoCents(ventasEnEfectivo, ventas.size, desglose),
        )
    }

    /**
     * 🔴 CONTRATO CON EL SERVIDOR (`NOTA_ANTES_DE_ABRIR` en `avoqado-server/src/services/shared/cashDrawerPosting.ts`), como
     * [PREFIJO_REEMBOLSO]: la nota de la venta en efectivo que se cobró ANTES de abrir la caja y el SERVIDOR sumó a la apertura del
     * mismo día («Antes de abrir la caja · 09:11»). Varias cajas, hz:de3ca3e4:D1.
     */
    const val PREFIJO_ANTES_DE_ABRIR = "Antes de abrir la caja · "

    /** Lo cobrado antes de abrir la caja que ya va dentro del esperado: su suma y la hora del primero («09:11»). */
    data class AntesDeAbrir(val cents: Int, val desde: String)

    /**
     * Suma los movimientos cuya nota empieza con [PREFIJO_ANTES_DE_ABRIR] (con su signo, como el esperado). La hora es la más temprana
     * del día de negocio: antes de las 4:00 cuenta como el final del día (las 01:10 van después de las 23:50). null = no hubo.
     */
    fun antesDeAbrir(events: List<CashDrawerEventEntity>): AntesDeAbrir? {
        val delPrefijo = events.filter { it.note?.startsWith(PREFIJO_ANTES_DE_ABRIR) == true }
        if (delPrefijo.isEmpty()) return null
        val cents = delPrefijo.sumOf { if (it.type == CashDrawerEventType.PAY_OUT.name) -it.amountCents else it.amountCents }
        if (cents == 0) return null
        val horas = delPrefijo.mapNotNull { e -> e.note?.removePrefix(PREFIJO_ANTES_DE_ABRIR)?.trim()?.takeIf { HORA_HH_MM.matches(it) } }
        val desde = horas.minByOrNull { h -> h.substringBefore(':').toInt().let { if (it < 4) it + 24 else it } * 60 + h.substringAfter(':').toInt() }
            ?: return AntesDeAbrir(cents, "--:--")
        return AntesDeAbrir(cents, desde)
    }

    private val HORA_HH_MM = Regex("""\d{2}:\d{2}""")

    /** «Incluye $326.00 cobrados antes de abrir la caja (09:11)»: va justo arriba de la diferencia. */
    fun lineaAntesDeAbrir(a: AntesDeAbrir): String =
        "Incluye ${com.avoqado.pos.core.util.formatMoneyFromCents(a.cents)} cobrados antes de abrir la caja (${a.desde})"

    /** «Caja: Barra»: sólo cuando la caja NO es la principal (la principal no lleva renglón: así sale hoy). */
    fun lineaDeLaCaja(session: CashDrawerSessionEntity, nombreDeLaCaja: String?): String? =
        if (session.cajaId.isNullOrBlank()) null else nombreDeLaCaja?.takeIf { it.isNotBlank() }?.let { "Caja: $it" }

    /** «+$0.08» / «-$0.42» del renglón «Redondeo de efectivo» (ASCII en el papel, como los demás importes). */
    fun importeDelRedondeo(cents: Int): String =
        (if (cents > 0) "+" else "") + com.avoqado.pos.core.util.formatMoneyFromCents(cents)

    /** «LLEGÓ DESPUÉS»: un renglón por movimiento (tipo e importe, luego hora y aparato), el total y la diferencia con eso. */
    private fun imprimirLlegoDespues(p: ESCPOSPrinter, l: LoQueLlegoDespues, cierre: Long?, ancho: Int) {
        p.setBold(true)
        p.printLine(LlegoDespues.TITULO.uppercase())
        p.setBold(false)
        com.avoqado.pos.printing.receiptlayout.ReceiptText.wrap(LlegoDespues.EXPLICACION, ancho).forEach { p.printLine(it) }
        l.movimientos.forEach { m ->
            p.printTwoColumns(LlegoDespues.etiquetaDelTipo(m), LlegoDespues.importeConSigno(m.montoCents))
            p.printLine("  " + LlegoDespues.detalle(m, cierre))
        }
        if (l.siguiente != null) p.printLine("Hay más: velos en la pantalla.")
        p.setBold(true)
        p.printTwoColumns("Total", LlegoDespues.importeConSigno(l.totalCents))
        p.setBold(false)
        LlegoDespues.lineaDeDiferencia(l.diferenciaCents)?.let { linea ->
            com.avoqado.pos.printing.receiptlayout.ReceiptText.wrap(linea, ancho).forEach { p.printLine(it) }
        }
    }

    fun build(
        session: CashDrawerSessionEntity,
        events: List<CashDrawerEventEntity>,
        /** `null` = no se pudo consultar; vacía = no hubo cobros. */
        tenders: List<CashDrawerRepository.TenderRow>?,
        venueName: String,
        paperWidth: com.avoqado.pos.printing.data.model.PaperWidth,
        isPartial: Boolean,
        /** Conteo ciego: en el corte PARCIAL el esperado sólo se imprime a quien tiene permiso. */
        showExpected: Boolean = true,
        /**
         * 🔴 La impresora INTEGRADA de Sunmi arranca en multibyte (GB18030) y se
         * come los bytes Latin-1 que le mandamos: el papel sale EN BLANCO y ni
         * corta. Hay que pasarla a un solo byte con `FS .` ANTES de escribir.
         *
         * Esto ya estaba resuelto en el resto de la app vía `escposFor`, y este
         * builder lo perdió al construir el ESCPOSPrinter por su cuenta. Salió
         * imprimiendo el primer corte en la D3.
         */
        switchToSingleByteFirst: Boolean = false,
        tablaDeAcentos: com.avoqado.pos.printing.data.model.TablaDeAcentos = com.avoqado.pos.printing.data.model.TablaDeAcentos.WINDOWS_1252,
        /** El corrimiento que el negocio le puso a su impresora: sin él, en un rollo angosto sale mocho de la izquierda. */
        leftMarginChars: Int = 0,
        /**
         * 🔴 El corte salió SIN confirmarlo con el servidor (sin red): sólo trae lo que registró
         * este aparato. Lo que escribe el servidor —el egreso de un reembolso, la venta en efectivo
         * de la terminal— puede faltar, y el papel se archiva: tiene que decirlo, o un faltante
         * inventado queda como prueba (Testarudo, 28-sep-2026).
         */
        sinConfirmar: Boolean = false,
        /** Con [sinConfirmar]: no es por la red, el SERVIDOR no aceptó el cierre ([AVISO_CIERRE_RECHAZADO]). */
        cierreRechazado: Boolean = false,
        /** Con [sinConfirmar]: el SERVIDOR no conoce esta caja ([AVISO_CAJA_NO_REGISTRADA]). */
        noRegistrada: Boolean = false,
        /**
         * Vales por área de UN día que nadie cobró, con la fecha de ese día (hz:ddfcd1d0:D2). `null` = no hay dato (el negocio
         * no usa vales, no hubo conexión para consultarlos, o el corte es de otro día): la sección NO sale. Con dato y cero
         * pendientes sí sale, y lo dice: el papel se archiva y «no se consultó» no puede leerse como «no hubo».
         */
        valesSinCobrar: ValesDelDia? = null,
        /** Lo que dice una caja cerrada sin conteo ([textoSinConteo]). */
        textoSinConteo: String = SIN_CONTEO,
        /** [conteoNoGuardado], bajo el conteo oficial de una caja que contó este aparato y cerró otro. `null` = no aplica. */
        conteoNoGuardado: String? = null,
        /** Varias cajas: el nombre de la caja del corte; sólo se imprime si NO es la principal ([lineaDeLaCaja]). */
        nombreDeLaCaja: String? = null,
        /** El SERVIDOR firmó el corte ([CashDrawerRepository.CorteDeLaCaja.firmaDelServidor]): esperado y diferencia son los suyos. */
        firmado: Boolean = false,
        /** Lo que llegó después de la firma; sale debajo del corte sólo si hay algo (plan v12 §5). */
        llegoDespues: LoQueLlegoDespues? = null,
        /** «Ventas por categoría» (hz:310453f8:D3). `null` = la sección no sale. */
        ventasPorCategoria: VentasPorCategoria? = null,
    ): ByteArray {
        val fecha = java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy", java.util.Locale("es", "MX"))
        val hora = java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale("es", "MX"))
        // El signo va ANTES del símbolo («-$129.00»), como en pantalla (`formatMoneyFromCents`).
        fun money(cents: Int) = com.avoqado.pos.core.util.formatMoneyFromCents(cents)
        fun at(millis: Long) = com.avoqado.pos.core.util.VenueTimeZone.at(java.time.Instant.ofEpochMilli(millis))

        val c = cifras(session, events, tenders, if (firmado && !isPartial) LlegoDespues.esperadoFirmadoCents(session) else null)
        val cashSales = c.ventasEnEfectivoCents
        val payIns = c.ingresosCents
        val payOuts = c.egresosCents
        val reembolsos = c.reembolsosCents
        val expected = c.esperadoCents
        val actual = session.actualAmountCents ?: 0
        val diff = actual - expected
        @Suppress("NAME_SHADOWING")
        val tenders = desgloseCreible(events, tenders)
        val hasServerBreakdown = tenders != null
        val totalSales = c.ventasCents
        val txCount = c.transacciones
        // Conteo ciego: corte PARCIAL de quien no tiene `cash-drawer:view-expected`.
        val ciego = isPartial && !showExpected

        val p = ESCPOSPrinter(paperWidth, switchToSingleByteFirst, leftMarginChars, tablaDeAcentos = tablaDeAcentos)
        p.reset()
        p.setAlignment(ESCPOSPrinter.TextAlignment.CENTER)
        p.setBold(true)
        p.setLargeText(true)
        p.printLine(if (isPartial) "CORTE PARCIAL" else "CORTE DE CAJA")
        p.setLargeText(false)
        p.printLine(venueName)
        p.setBold(false)
        if (isPartial) {
            // Que quede en el papel: este ticket NO cerró el turno. Sin esto, dos
            // cortes del mismo día se confunden y alguien cuadra contra el equivocado.
            p.setBold(true)
            p.printLine("LA CAJA SIGUE ABIERTA")
            p.setBold(false)
        }
        p.printLine(at(session.openedAt).format(fecha))
        p.printLine(
            if (isPartial) {
                "Apertura: " + at(session.openedAt).format(hora) +
                    "  Impreso: " + com.avoqado.pos.core.util.VenueTimeZone.now().format(hora)
            } else {
                "Apertura: " + at(session.openedAt).format(hora) +
                    "  Cierre: " + (session.closedAt?.let { at(it).format(hora) } ?: "--")
            },
        )
        p.printLine("Operador: ${session.openedByName}")
        lineaDeLaCaja(session, nombreDeLaCaja)?.let { p.printLine(it) }
        p.printDivider()

        p.setAlignment(ESCPOSPrinter.TextAlignment.LEFT)
        val partes = partesDelCorte(tenders)
        // hz:ae1ef5f1:D7: el corte de una caja que nunca se registró no habla de ventas: van a la otra caja, y aquí se quedarían en $0.
        if (!noRegistrada) {
            p.setBold(true)
            p.printLine(if (hasServerBreakdown) "RESUMEN DE VENTAS" else "RESUMEN DE VENTAS (EFECTIVO)")
            p.setBold(false)
            // «Netas»: el desglose del server ya resta los reembolsos (una venta de $138 devuelta entera da $0).
            if (showExpected || !isPartial) p.printTwoColumns(if (hasServerBreakdown) "Ventas netas" else "Ventas en efectivo", money(totalSales))
            // 🔴 `txCount` cuenta SOLO las ventas en efectivo del cajón (es lo único
            // que el cajón conoce), pero `totalSales` incluye tarjeta y otros cuando
            // el server manda el desglose. Sin decirlo, las tres filas se leen como
            // un bloque coherente y no lo son: "$10,274.73 / 3 transacciones" hace
            // creer que hubo 3 ventas de ~$3,425, y el ticket promedio no
            // corresponde a nada visible. Se etiqueta el alcance en vez de inventar
            // un promedio: el server no manda el conteo total.
            // Mismos textos en avoqado-ios (CortePrinter.swift).
            p.printTwoColumns(if (hasServerBreakdown) "Transacciones en efectivo" else "Transacciones", "$txCount")
            // Ciego: promedio × transacciones = ventas en efectivo, o sea el esperado en una suma.
            if (!ciego) {
                p.printTwoColumns(
                    if (hasServerBreakdown) "Ticket promedio en efectivo" else "Ticket promedio",
                    money(c.ticketPromedioCents),
                )
            }
            p.printDivider()

            p.setBold(true)
            p.printLine("DESGLOSE POR FORMA DE PAGO")
            p.setBold(false)
    // 🔴 Tres casos, no dos. El servidor contestando "no hubo cobros" NO es lo mismo que no
            // haber podido preguntar, y el ticket impreso queda en el cajón como comprobante: decir
            // "sin conexión" cuando sí la había vuelve el papel una prueba falsa de lo que pasó.
            // Conteo ciego: el renglón se queda (se sabe que hubo ese método) pero sin importe.
            fun renglon(method: String, cents: Int) =
                p.printTwoColumns(tenderLabel(method), if (ciego && ocultoEnCiego(method)) "--" else money(cents))
            if (hasServerBreakdown && tenders.orEmpty().isEmpty()) {
                renglon("CASH", cashSales)
                p.printLine("No hubo cobros en este corte.")
            } else if (partes != null) {
                // hz:80ad6cb1:D1: «Corte que cuadra con el banco»: Efectivo, «Lo deposita Avoqado» y «Otras formas de pago».
                partes.forEach { parte ->
                    parte.titulo?.let { titulo ->
                        p.setBold(true)
                        p.printLine(titulo)
                        p.setBold(false)
                        if (titulo == LO_DEPOSITA_AVOQADO) p.printLine(ANTES_DE_COMISIONES)
                    }
                    val sangria = if (parte.titulo == null) "" else "  "
                    // Codex r7 #10: el nombre se parte en renglones, nunca se recorta (dos vales largos salían iguales en 58 mm).
                    parte.renglones.forEach { r ->
                        val importe = if (ciego && ocultoEnCiego(r.method)) "--" else money(r.totalCents)
                        ReceiptText.twoColumnLines(r.etiqueta, importe, paperWidth.charsPerLine - sangria.length)
                            .forEach { p.printLine(sangria + it) }
                    }
                }
            } else if (hasServerBreakdown) {
                tenders.orEmpty().sortedByDescending { it.totalCents }.forEach { renglon(it.method, it.totalCents) }
            } else {
                renglon("CASH", cashSales)
                p.printLine("No se pudo consultar el desglose.")
                p.printLine("Tarjeta y otros medios aparecerán al")
                p.printLine("volver a imprimirlo con conexión.")
            }
            if (ciego) p.printLine(OCULTO_CIEGO)
            p.printDivider()
        }

        // PROPINAS — su propia sección, como en el Corte Z de SoftRestaurant.
        //
        // Va aparte porque la propina NO es dinero del negocio: se le entrega al
        // mesero. Antes iba sumada dentro de cada método sin distinguirse, así que
        // el corte enseñaba "Efectivo $5,158" sin decir que $552 de ahí eran
        // propinas que hay que sacar del cajón. El total de cada método sigue
        // incluyéndolas —es lo que hay físicamente— pero ahora se ve cuánto es.
        val tips = tenders.orEmpty().filter { it.tipsCents != 0 }
        val propinas = propinasDelCorte(tenders, partes, ciego)
        if (propinas.isNotEmpty()) {
            p.setBold(true)
            p.printLine("PROPINAS")
            p.setBold(false)
            propinas.forEach {
                ReceiptText.twoColumnLines(it.nombre, if (it.oculta) "--" else money(it.cents), paperWidth.charsPerLine).forEach { l -> p.printLine(l) }
            }
            // hz:80ad6cb1:D1: con las tres partes, en el conteo ciego tampoco se ven el total ni lo que está en el cajón.
            val ocultarTotales = ciego && escondeComoTresPartes(tenders, partes)
            p.setBold(true)
            p.printTwoColumns("Total propinas", if (ocultarTotales) "--" else money(tips.sumOf { it.tipsCents }))
            p.setBold(false)
            val propinaEfectivo = tips.firstOrNull { it.method == "CASH" }?.tipsCents ?: 0
            if (propinaEfectivo > 0 && !ocultarTotales) {
                // De lo que hay en el cajón, esto le toca al personal.
                //
                // NO se pide registrar un egreso: el arqueo se cuenta ANTES de repartir,
                // así que la propina tiene que estar adentro para que cuadre (el efectivo
                // esperado del server ya la incluye). El egreso sólo haría falta si se
                // repartiera a media jornada, y eso desharía el cuadre del cierre.
                p.printLine("De estas, " + money(propinaEfectivo) + " estan en el cajon")
                p.printLine("y le tocan al personal. Repartelas al cerrar.")
            }
            p.printDivider()
        }

        p.setBold(true)
        p.printLine("MOVIMIENTOS DE EFECTIVO")
        p.setBold(false)
        p.printTwoColumns("Monto inicial", money(session.startingAmountCents))
        if (!noRegistrada && (showExpected || !isPartial)) {
            p.printTwoColumns("Ventas en efectivo", "+" + money(cashSales))
            // Redondeo de efectivo: aparte, nunca dentro de las ventas; con el mismo candado del conteo ciego que las ventas.
            if (c.redondeoCents != 0) p.printTwoColumns("Redondeo de efectivo", importeDelRedondeo(c.redondeoCents))
        }
        if (!noRegistrada) { // se van a la otra caja, como sus ventas: aquí quedarían en $0
            p.printTwoColumns("Entradas de efectivo", "+" + money(payIns))
            p.printTwoColumns("Retiros de efectivo", "-" + money(payOuts))
            if (reembolsos > 0) {
                p.printTwoColumns("Reembolsos en efectivo", "-" + money(reembolsos))
            }
        }
        p.printDivider()
        p.setBold(true)
        when {
            noRegistrada -> Unit // restándole el conteo saldría la diferencia que ya no vale
            showExpected || !isPartial -> p.printTwoColumns("Efectivo esperado", money(expected))
            else -> p.printLine("Efectivo esperado: se revela al cerrar")
        }
        if (isPartial) {
            // NADA de "Conteo real" ni de diferencia: el dinero no se ha contado.
            // Imprimir "Faltante $1,058.00" aquí sería inventar un descuadre.
            p.setBold(false)
            p.printLine("Cuenta el cajón y cierra la caja para")
            p.printLine("obtener el corte definitivo.")
        } else if (sinConteo(session)) {
            p.printLine(textoSinConteo)
            p.setBold(false)
        } else {
            p.printTwoColumns("Conteo real", money(actual))
            // Varias cajas: lo cobrado antes de abrir ya está en el esperado; se dice justo arriba de la diferencia (envuelto al papel).
            antesDeAbrir(events)?.let { a ->
                p.setBold(false)
                com.avoqado.pos.printing.receiptlayout.ReceiptText.wrap(lineaAntesDeAbrir(a), paperWidth.charsPerLine).forEach { p.printLine(it) }
                p.setBold(true)
            }
            // D2: sin confirmar, ni sobrante ni faltante: la diferencia con su signo y «por confirmar».
            when {
                noRegistrada -> Unit // hz:ae1ef5f1:D7: sin diferencia ([AVISO_CAJA_NO_REGISTRADA])
                sinConfirmar && diff != 0 -> p.printTwoColumns(ETIQUETA_POR_CONFIRMAR_TICKET, (if (diff > 0) "+" else "") + money(diff))
                else -> p.printTwoColumns(etiquetaDeDiferencia(diff, sinConfirmar = false), money(kotlin.math.abs(diff)))
            }
            p.setBold(false)
            // Cierre con fondo (D6): dos renglones de registro leídos de la nota; el papel nunca da órdenes.
            CierreConFondo.cuentaDeLaNota(session.closingNote)?.let {
                p.printTwoColumns(CierreConFondo.RENGLON_FONDO, money(it.fondoCents))
                p.printTwoColumns(CierreConFondo.RENGLON_RETIRO, money(it.retiroCents))
            }
            // En dos renglones: cabe en el papel de 58 mm.
            conteoNoGuardado?.split(": ", limit = 2)?.let { partes -> partes.forEachIndexed { i, t -> p.printLine(if (i < partes.lastIndex) "$t:" else t) } }
        }
        if (!isPartial && llegoDespues?.hayAlgo == true) {
            p.printDivider()
            imprimirLlegoDespues(p, llegoDespues, session.closedAt, paperWidth.charsPerLine)
        }
        // Después del efectivo, que es lo primero que busca quien cuenta.
        CategoriasDelCorte.aLaVista(ventasPorCategoria, events, isPartial, ciego)?.let {
            p.printDivider()
            CategoriasDelCorte.imprimir(p, it, totalSales.takeIf { hasServerBreakdown }, paperWidth.charsPerLine)
        }
        if (valesSinCobrar != null) {
            p.printDivider()
            ValesSinCobrar.imprimir(p, valesSinCobrar, paperWidth.charsPerLine)
        }
        if (sinConfirmar) {
            p.printDivider()
            when {
                noRegistrada -> TICKET_CAJA_NO_REGISTRADA
                cierreRechazado -> TICKET_CIERRE_RECHAZADO
                else -> TICKET_SIN_CONFIRMAR
            }.forEach { p.printLine(it) }
        }
        p.feedLines(3)
        p.cut()
        return p.getData()
    }
}
