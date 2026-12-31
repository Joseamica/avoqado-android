package com.avoqado.pos.transactions.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 🔴 Las dos reglas que deciden CUÁNTO dinero se devuelve desde la hoja de reembolso.
 *
 * Origen: Testarudo, 2026-09-11. Al revisar esa pantalla salió que el importe se
 * convertía a centavos con `(pesos * 100).toInt()`, que TRUNCA. El dashboard web y iOS
 * redondean; Android era el único que cortaba, y siempre en contra del cliente.
 */
class RefundSubmitRulesTest {

    // ── El importe se redondea, nunca se trunca ──────────────────────────────────────

    /**
     * El barrido es el que de verdad guarda esto: un puñado de ejemplos elegidos a mano
     * se puede colar entre los valores que el truncamiento sí acierta. Con `toInt()`
     * caen 1 145 de estos 20 000.
     */
    @Test
    fun `todo importe de 1 centavo a 200 pesos vuelve a sus centavos exactos`() {
        val fallos = mutableListOf<String>()
        for (centavos in 1..20_000) {
            val pesos = centavos / 100.0
            val obtenido = centavosDelImporte(pesos)
            if (obtenido != centavos) {
                fallos += "$%.2f → %d (esperado %d)".format(pesos, obtenido, centavos)
            }
        }
        assertEquals(
            "El importe se está truncando en vez de redondear; el cliente recibe de menos en: " +
                fallos.take(5).joinToString("; ") + " … (${fallos.size} importes afectados)",
            emptyList<String>(),
            fallos,
        )
    }

    @Test
    fun `los casos que el truncamiento corta en un centavo`() {
        // Cada uno reproducido: 4.35 * 100 vale 434.99999999999994 en doble.
        assertEquals(29, centavosDelImporte(0.29))
        assertEquals(113, centavosDelImporte(1.13))
        assertEquals(201, centavosDelImporte(2.01))
        assertEquals(435, centavosDelImporte(4.35))
    }

    @Test
    fun `los importes redondos no cambian`() {
        assertEquals(0, centavosDelImporte(0.0))
        assertEquals(5_000, centavosDelImporte(50.0))
        assertEquals(6_500, centavosDelImporte(65.0))
        assertEquals(53_290, centavosDelImporte(532.90))
    }

    // ── La propina: el CERO es una decisión, no un vacío ─────────────────────────────

    @Test
    fun `desmarcar la propina manda 0 y deja intacta la del mesero`() {
        assertEquals(0, tipRefundCentsParaEnvio(paymentTipAmount = 68.45, includeTip = false))
    }

    @Test
    fun `con la propina marcada no se manda nada y reparte el servidor`() {
        assertNull(tipRefundCentsParaEnvio(paymentTipAmount = 68.45, includeTip = true))
    }

    @Test
    fun `un cobro sin propina nunca manda el campo, marque lo que marque`() {
        assertNull(tipRefundCentsParaEnvio(paymentTipAmount = 0.0, includeTip = false))
        assertNull(tipRefundCentsParaEnvio(paymentTipAmount = 0.0, includeTip = true))
    }

    // ── El TOPE depende de si la propina viaja ───────────────────────────────────────
    //
    // Testarudo, 17-sep-2026: cobro CASH de $200 + $20. El cajero desmarcó «Incluir
    // propina» y dejó el importe en $220 (el máximo que la hoja mostraba INCLUÍA la
    // propina). La app mandó `amount: 22000, tipRefundCents: 0` y el servidor rechazó,
    // con razón, «Sale portion of refund (22000) exceeds original sale amount (20000)».
    // Cinco 400 seguidos; el reembolso salió 4.7 h después por otro camino.

    @Test
    fun `con la propina incluida el tope es todo lo disponible`() {
        assertEquals(220.0, topeReembolsable(remainingRefundable = 220.0, remainingRefundableSale = 200.0, paymentTipAmount = 20.0, includeTip = true), 0.0)
    }

    @Test
    fun `sin la propina el tope es la venta restante que manda el servidor`() {
        assertEquals(200.0, topeReembolsable(remainingRefundable = 220.0, remainingRefundableSale = 200.0, paymentTipAmount = 20.0, includeTip = false), 0.0)
    }

    @Test
    fun `con devoluciones previas manda la venta restante del servidor, no una resta local`() {
        // $200 + $20; ya se devolvieron $50 de venta + $5 de propina ⇒ disponible $165, venta restante $150.
        assertEquals(150.0, topeReembolsable(remainingRefundable = 165.0, remainingRefundableSale = 150.0, paymentTipAmount = 20.0, includeTip = false), 0.0)
    }

    @Test
    fun `sin la propina y con un servidor viejo (sin saldo por componente) el tope es lo disponible menos la propina`() {
        assertEquals(200.0, topeReembolsable(remainingRefundable = 220.0, remainingRefundableSale = null, paymentTipAmount = 20.0, includeTip = false), 0.0)
    }

    @Test
    fun `el tope nunca baja de cero`() {
        assertEquals(0.0, topeReembolsable(remainingRefundable = 15.0, remainingRefundableSale = null, paymentTipAmount = 20.0, includeTip = false), 0.0)
    }

    @Test
    fun `un cobro sin propina tiene el mismo tope marque lo que marque`() {
        assertEquals(80.0, topeReembolsable(remainingRefundable = 80.0, remainingRefundableSale = 80.0, paymentTipAmount = 0.0, includeTip = false), 0.0)
        assertEquals(80.0, topeReembolsable(remainingRefundable = 80.0, remainingRefundableSale = null, paymentTipAmount = 0.0, includeTip = true), 0.0)
    }

    // ── Al bajar el tope, el importe escrito se recorta; lo que cabe no se toca ──────
    //
    // Codex (20-sep-2026): «quien escribió $50 sin propina quiere devolver $50» — no se
    // resta la propina de cualquier importe manual; sólo se recorta lo que ya no cabe.

    @Test
    fun `un importe por encima del nuevo tope se recorta al tope`() {
        assertEquals("200.00", importeAjustadoAlTope(amountStr = "220", tope = 200.0))
        assertEquals("200.00", importeAjustadoAlTope(amountStr = "220,00", tope = 200.0))
    }

    @Test
    fun `un importe que cabe no se toca ni se reformatea`() {
        assertEquals("50", importeAjustadoAlTope(amountStr = "50", tope = 200.0))
        assertEquals("", importeAjustadoAlTope(amountStr = "", tope = 200.0))
        assertEquals("abc", importeAjustadoAlTope(amountStr = "abc", tope = 200.0))
    }

    // ── La coma del importe: de miles o decimal (hz:bbceb700:D14) ─────────────────────

    @Test
    fun `la coma seguida de tres cifras es de miles`() {
        assertEquals(1500.0, importeTecleado("1,500")!!, 0.0)
        assertEquals(1500.0, importeTecleado("1,500.")!!, 0.0)
        assertEquals(1500.5, importeTecleado("1,500.50")!!, 0.0)
        assertEquals(12345.0, importeTecleado("12,345")!!, 0.0)
        assertEquals(1234567.89, importeTecleado("1,234,567.89")!!, 0.0)
    }

    @Test
    fun `la coma de los centavos y lo demas se leen como siempre`() {
        assertEquals(12.5, importeTecleado("12,5")!!, 0.0)
        assertEquals(12.5, importeTecleado("12,50")!!, 0.0)
        assertEquals(1500.0, importeTecleado("1500,00")!!, 0.0)
        assertEquals(1500.0, importeTecleado("1500")!!, 0.0)
        assertEquals(0.5, importeTecleado("0,500")!!, 0.0)
        for (texto in listOf("", "abc", "1,500,00", "1.500,00", "1,,500")) assertNull(texto, importeTecleado(texto))
    }

    @Test
    fun `un espacio o un salto de linea en las orillas no cambia el importe`() {
        // El teclado numérico trae la tecla de espacio; un importe pegado puede traer un salto de línea.
        for (texto in listOf("1,500 ", " 1,500", "1,500\n", "1,500\u00A0")) assertEquals(texto, 1500.0, importeTecleado(texto)!!, 0.0)
        assertEquals(12.5, importeTecleado("12,50 ")!!, 0.0)
        assertEquals("200.00", importeAjustadoAlTope(amountStr = "1,500 ", tope = 200.0))
        assertNull(importeTecleado("1 500"))
    }

    @Test
    fun `al bajar el tope, mil quinientos con coma se recorta y no se confunde con uno cincuenta`() {
        assertEquals("200.00", importeAjustadoAlTope(amountStr = "1,500", tope = 200.0))
        assertEquals("1,500", importeAjustadoAlTope(amountStr = "1,500", tope = 1500.0))
    }

    // ── Reembolso por artículos: la casilla «Incluir propina» ─────────────────────────

    @Test
    fun `arranca marcada al devolver toda la venta que queda`() {
        assertTrue(propinaMarcadaPorDefecto(145.0, 145.0))
    }

    @Test
    fun `arranca desmarcada al devolver una parte`() {
        assertFalse(propinaMarcadaPorDefecto(65.0, 145.0))
    }

    @Test
    fun `uno o dos centavos de redondeo del reparto de unidades no la desmarcan`() {
        assertTrue(propinaMarcadaPorDefecto(144.99, 145.0))
        assertTrue(propinaMarcadaPorDefecto(144.98, 145.0))
    }

    @Test
    fun `tres centavos ya no son redondeo`() {
        assertFalse(propinaMarcadaPorDefecto(144.97, 145.0))
    }

    @Test
    fun `servidor viejo sin venta restante arranca desmarcada`() {
        assertFalse(propinaMarcadaPorDefecto(145.0, null))
    }

    @Test
    fun `sin articulos elegidos no arranca marcada`() {
        assertFalse(propinaMarcadaPorDefecto(0.0, 0.0))
    }

    // Firma: (marcada, propinaRestante, totalRestante, importeArticulos). Cobro de $145 + $14.50 sin acumulado
    // histórico ⇒ total restante $159.50.

    @Test
    fun `marcada manda la propina restante en centavos redondeados`() {
        assertEquals(1450, tipRefundCentsPorArticulos(true, 14.5, 159.5, 145.0))
        assertEquals(435, tipRefundCentsPorArticulos(true, 4.35, 100.0, 50.0))
    }

    @Test
    fun `desmarcada no manda el campo`() {
        assertNull(tipRefundCentsPorArticulos(false, 14.5, 159.5, 145.0))
    }

    @Test
    fun `sin propina restante no manda el campo aunque este marcada`() {
        assertNull(tipRefundCentsPorArticulos(true, null, 159.5, 145.0))
        assertNull(tipRefundCentsPorArticulos(true, 0.0, 159.5, 145.0))
    }

    @Test
    fun `sin acumulado historico la propina completa cabe y no cambia`() {
        // total = venta + propina: $159.50 − $145 = $14.50 = la propina restante.
        assertEquals(1450, tipRefundCentsPorArticulos(true, 14.5, 159.5, 145.0))
    }

    @Test
    fun `con acumulado historico sin filas la propina se topa con lo que queda del total`() {
        // $145 + $14.50 con $9.50 devueltos sin filas: el total restante es $150. Todos los artículos ($145)
        // dejan $5.00; mandar los $14.50 completos daba $159.50 y el servidor respondía 400.
        assertEquals(500, tipRefundCentsPorArticulos(true, 14.5, 150.0, 145.0))
    }

    @Test
    fun `articulos que agotan el total no mandan el campo`() {
        assertNull(tipRefundCentsPorArticulos(true, 14.5, 145.0, 145.0))
        assertNull(tipRefundCentsPorArticulos(true, 14.5, 100.0, 145.0))
    }

    @Test
    fun `el tope del total se calcula en centavos enteros`() {
        // En dobles 1.0 − 0.67 = 0.33000000000000007; en centavos son 33 exactos.
        assertEquals(33, tipRefundCentsPorArticulos(true, 14.5, 1.0, 0.67))
    }

    @Test
    fun `sin total restante conocido se comporta como antes`() {
        assertEquals(1450, tipRefundCentsPorArticulos(true, 14.5, null, 145.0))
    }

    // ── ¿Se abre en la terminal o se reembolsa como el efectivo? ─────────────────────

    /**
     * P1 Testarudo, 30-sep-2026: una transferencia de $10,334 pedía «Abrir en la terminal». Regla del
     * founder: sólo la tarjeta presente en NUESTRA terminal va a la terminal; todo lo demás (transferencia,
     * tipos de pago del negocio, tarjeta de otra terminal) se reembolsa como el efectivo. Manda el servidor.
     */
    @Test
    fun `manda el veredicto del servidor, diga lo que diga el metodo`() {
        assertTrue(seDevuelveEnTerminal(refundOnTerminal = true, method = "DEBIT_CARD"))
        // «Tarjeta de crédito» registrada a mano: el método dice tarjeta, la terminal nunca la cobró.
        assertFalse(seDevuelveEnTerminal(refundOnTerminal = false, method = "CREDIT_CARD"))
    }

    @Test
    fun `servidor anterior sin el campo cae a la regla vieja del servidor solo tarjeta`() {
        assertTrue(seDevuelveEnTerminal(refundOnTerminal = null, method = "CREDIT_CARD"))
        assertTrue(seDevuelveEnTerminal(refundOnTerminal = null, method = "DEBIT_CARD"))
        listOf("CASH", "BANK_TRANSFER", "TRANSFER", "OTHER", "DIGITAL_WALLET", "CRYPTOCURRENCY", null).forEach {
            assertFalse("$it no se abre en la terminal", seDevuelveEnTerminal(refundOnTerminal = null, method = it))
        }
    }

    // ── Devolver con (30-sep-2026) ─────────────────────────────────────────────────────

    @Test
    fun `efectivo ofrece efectivo de la caja y transferencia`() {
        assertEquals(
            listOf(OpcionDeDevolucion(null, "Efectivo de la caja"), OpcionDeDevolucion("BANK_TRANSFER", "Transferencia")),
            opcionesParaDevolver("CASH", null),
        )
    }

    @Test
    fun `transferencia ofrece transferencia y efectivo de la caja`() {
        assertEquals(
            listOf(OpcionDeDevolucion(null, "Transferencia"), OpcionDeDevolucion("CASH", "Efectivo de la caja")),
            opcionesParaDevolver("BANK_TRANSFER", "Transferencia"),
        )
    }

    @Test
    fun `un metodo propio ofrece su nombre mas las dos`() {
        assertEquals(
            listOf(
                OpcionDeDevolucion(null, "Vale de despensa"),
                OpcionDeDevolucion("CASH", "Efectivo de la caja"),
                OpcionDeDevolucion("BANK_TRANSFER", "Transferencia"),
            ),
            opcionesParaDevolver("OTHER", "Vale de despensa"),
        )
        // Sin nombre del negocio: la etiqueta de siempre del método.
        assertEquals("Otro", opcionesParaDevolver("OTHER", null).first().label)
    }

    @Test
    fun `la leyenda dice si sale de la caja`() {
        assertEquals("Sale de la caja: el corte lo descuenta solo.", leyendaDeDevolucion("BANK_TRANSFER", "CASH"))
        assertEquals("Sale de la caja: el corte lo descuenta solo.", leyendaDeDevolucion("CASH", null))
        assertEquals("Tú le haces la transferencia; aquí sólo queda registrado.", leyendaDeDevolucion("CASH", "BANK_TRANSFER"))
        assertEquals("Se devuelve por el mismo medio con que se pagó.", leyendaDeDevolucion("OTHER", null))
        // Transferencia original sin cambiar: la leyenda va por el método EFECTIVO (Codex P2 #8).
        assertEquals("Tú le haces la transferencia; aquí sólo queda registrado.", leyendaDeDevolucion("BANK_TRANSFER", null))
    }

    @Test
    fun `el aviso de solo registro sale cuando no hay terminal ni es efectivo`() {
        assertEquals(false, avisoDeSoloRegistro(enTerminal = false, hayOpciones = false, escogido = null, method = "CASH"))
        assertEquals(false, avisoDeSoloRegistro(enTerminal = true, hayOpciones = false, escogido = null, method = "CREDIT_CARD"))
        assertEquals(false, avisoDeSoloRegistro(enTerminal = false, hayOpciones = true, escogido = null, method = "BANK_TRANSFER"))
        assertEquals(true, avisoDeSoloRegistro(enTerminal = false, hayOpciones = false, escogido = null, method = "CREDIT_CARD"))
        assertEquals(true, avisoDeSoloRegistro(enTerminal = false, hayOpciones = false, escogido = null, method = "BANK_TRANSFER"))
    }

    // hz:801a9cf9:D3: desde que existe la pastilla «Saldo a favor» casi siempre hay opciones, y este cobro se quedó sin aviso.
    @Test
    fun `tarjeta de otra terminal con la pastilla de saldo a favor avisa que solo se registra`() {
        assertEquals(true, avisoDeSoloRegistro(enTerminal = false, hayOpciones = true, escogido = null, method = "CREDIT_CARD"))
        // Otra forma de pago del negocio, igual. La que cuenta como efectivo de la caja también llega como `OTHER`: ver el límite en la regla.
        assertEquals(true, avisoDeSoloRegistro(enTerminal = false, hayOpciones = true, escogido = null, method = "OTHER"))
    }

    @Test
    fun `con pastillas el aviso sigue a lo escogido y no sale si el dinero no lo regresa una persona por fuera`() {
        assertEquals(false, avisoDeSoloRegistro(enTerminal = false, hayOpciones = true, escogido = DEVOLVER_CON_SALDO, method = "CREDIT_CARD"))
        assertEquals(false, avisoDeSoloRegistro(enTerminal = true, hayOpciones = true, escogido = null, method = "CREDIT_CARD"))
        assertEquals(false, avisoDeSoloRegistro(enTerminal = false, hayOpciones = true, escogido = null, method = "CASH"))
        assertEquals(false, avisoDeSoloRegistro(enTerminal = false, hayOpciones = true, escogido = "CASH", method = "OTHER"))
        // Ésta ya lo dice su leyenda.
        assertEquals(false, avisoDeSoloRegistro(enTerminal = false, hayOpciones = true, escogido = "BANK_TRANSFER", method = "OTHER"))
    }

    // hz:801a9cf9:D5: con Uber o Rappi, «devuélvele el dinero» hacía que el negocio pagara dos veces.
    @Test
    fun `lo que cobro una app de reparto lo devuelve la app y no la cajera`() {
        assertEquals("Esto sólo lo registra: lo devuelve Uber Eats, no tú. Si aún no lo hace, que el cliente lo pida en su app.", avisoDeQuienDevuelve("DELIVERY_APP", "Uber Eats"))
        for (sinNombre in listOf(null, " ")) {
            assertEquals("Esto sólo lo registra: lo devuelve la app donde pidió, no tú. Si aún no lo hace, que el cliente lo pida en su app.", avisoDeQuienDevuelve("DELIVERY_APP", sinNombre))
        }
    }

    @Test
    fun `una forma del negocio que cuenta como efectivo sale de la caja y no avisa`() {
        assertEquals(null, avisoDeQuienDevuelve("CASH_DRAWER", "Vale de despensa"))
    }

    @Test
    fun `sin el dato o con uno que esta version no conoce dice lo de siempre`() {
        for (quien in listOf(null, "", "OTRO_NUEVO")) {
            assertEquals("Esto sólo lo registra: devuélvele el dinero por el mismo medio con que pagó.", avisoDeQuienDevuelve(quien, "Clip"))
        }
    }

    @Test
    fun `una etiqueta del negocio igual a una opcion fija pasa a original`() {
        val opciones = opcionesParaDevolver("OTHER", "Efectivo de la caja")
        assertEquals("Efectivo de la caja (original)", opciones.first().label)
        assertEquals(opciones.size, opciones.map { it.label }.toSet().size)
        assertEquals("transferencia (original)", opcionesParaDevolver("OTHER", " transferencia ").first().label)
    }

    // ── Devolver en efectivo un cobro que no fue en efectivo: qué se le avisa a quien no tiene el permiso (1-oct-2026) ──

    @Test
    fun `escoger efectivo sin el permiso y con el codigo del encargado activo avisa que el encargado lo autoriza`() {
        assertEquals(
            "Necesitarás que un gerente lo autorice con su PIN.",
            textoDeAutorizacionParaEfectivo(refundMethod = "CASH", puede = false, codigoDeEncargadoActivo = true),
        )
    }

    @Test
    fun `escoger efectivo sin el permiso y con el codigo del encargado apagado no promete un teclado que no existe`() {
        assertEquals(
            "Sólo un gerente puede reembolsar en efectivo: pídele que lo haga desde su usuario.",
            textoDeAutorizacionParaEfectivo(refundMethod = "CASH", puede = false, codigoDeEncargadoActivo = false),
        )
    }

    @Test
    fun `con el permiso no hay aviso, con el codigo prendido o apagado`() {
        assertNull(textoDeAutorizacionParaEfectivo(refundMethod = "CASH", puede = true, codigoDeEncargadoActivo = true))
        assertNull(textoDeAutorizacionParaEfectivo(refundMethod = "CASH", puede = true, codigoDeEncargadoActivo = false))
    }

    @Test
    fun `sin escoger efectivo no hay aviso aunque falte el permiso`() {
        assertNull(textoDeAutorizacionParaEfectivo(refundMethod = "BANK_TRANSFER", puede = false, codigoDeEncargadoActivo = true))
        assertNull(textoDeAutorizacionParaEfectivo(refundMethod = null, puede = false, codigoDeEncargadoActivo = false))
    }

    // QA en la CPad (1-oct): el cajero SÍ puede reembolsar; el 403 de efectivo decía «No tienes permiso para emitir reembolsos».
    @Test
    fun `el 403 de efectivo dice que lo que falta es devolver en efectivo y ofrece la salida`() {
        assertEquals(
            "No tienes permiso para reembolsar en efectivo. Reembólsalo por el mismo medio o pídele a un gerente que lo haga.",
            textoDeSinPermisoParaReembolsar(refundMethod = "CASH"),
        )
    }

    @Test
    fun `el 403 sin efectivo sigue siendo el de reembolsar`() {
        assertEquals("No tienes permiso para emitir reembolsos", textoDeSinPermisoParaReembolsar(refundMethod = null))
        assertEquals("No tienes permiso para emitir reembolsos", textoDeSinPermisoParaReembolsar(refundMethod = "BANK_TRANSFER"))
    }

    @Test fun `AN7 con saldo la unica opcion es Regresar a la tarjeta`() {
        for (metodo in listOf("OTHER", "CASH", "BANK_TRANSFER", "CREDIT_CARD", null)) {
            assertEquals(listOf(OpcionDeDevolucion(null, "Regresar a la tarjeta")), opcionesParaDevolver(metodo, "Tarjeta de regalo", true))
        }
    }
    @Test fun `AN7 sin bandera o con false conserva las opciones existentes`() {
        assertEquals(listOf(OpcionDeDevolucion(null,"Efectivo de la caja"),OpcionDeDevolucion("BANK_TRANSFER","Transferencia")), opcionesParaDevolver("CASH",null,false))
        assertEquals(listOf(OpcionDeDevolucion(null,"Transferencia"),OpcionDeDevolucion("CASH","Efectivo de la caja")), opcionesParaDevolver("BANK_TRANSFER",null,null))
    }
    @Test fun `AN7 saldo nunca anuncia solo registro`() {
        assertFalse(avisoDeSoloRegistro(false,false,null,"OTHER",true))
        assertFalse(avisoDeSoloRegistro(false,true,null,"OTHER",true))
    }
    @Test fun `AN7 el detalle conserva la bandera y el servidor viejo deja null`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        assertEquals(true,json.decodeFromString(Transaction.serializer(), """{"id":"p","refundToGiftCardBalance":true}""").refundToGiftCardBalance)
        assertNull(json.decodeFromString(Transaction.serializer(), """{"id":"p"}""").refundToGiftCardBalance)
    }
    @Test fun `AN7 sin red no devuelve saldo ni cancela venta y un doble toque no envia`() {
        assertFalse(puedeEnviarDevolucion(true,false,false,false))
        assertFalse(puedeEnviarDevolucion(false,true,false,false))
        assertFalse(puedeEnviarDevolucion(true,true,true,true))
        assertTrue(puedeEnviarDevolucion(true,false,true,false))
        assertTrue(puedeEnviarDevolucion(false,false,false,false))
    }
    @Test fun `AN7 solo completo ignora el importe parcial y conserva los centavos del disponible`() {
        assertEquals(500.01,importeParaDevolver(20.0,500.01,true),0.0)
        assertEquals(20.0,importeParaDevolver(20.0,500.01,false),0.0)
        assertEquals(0.0,importeParaDevolver(20.0,0.0,true),0.0)
    }

    // hz:0e9fdf20:D16: un producto de $800 pagado $300 + $500 apagaba el botón sin decir qué hacer.
    @Test
    fun `producto que no cabe en este cobro - un texto para todos los cobros, con el total a devolver`() {
        assertEquals(
            "Lo elegido suma $600.00 y de este cobro quedan $500.00. Quita productos o, si la cuenta se pagó con varios cobros, hazlo desde el que alcance. " +
                "Si ninguno alcanza, reembolsa $600.00 en total y sin propina: primero los que digan «Abrir en la terminal», con ese botón; lo que falte, por importe en los demás.",
            avisoDeProductosSobreElTope(productos = 600.0, queda = 500.0),
        )
    }

    @Test
    fun `cobro sin venta por devolver - no manda a quitar productos`() {
        assertEquals(
            "De este cobro ya no queda venta por reembolsar. Si la cuenta se pagó con varios cobros, hazlo desde otro.",
            avisoDeProductosSobreElTope(productos = 100.0, queda = 0.0),
        )
    }

    // hz:15ec4b14:D7: se escribía $50 y la terminal abría con todo el cobro.
    @Test
    fun `P1 D7 la terminal abre con lo que se escribio, y la propina quitada viaja en cero`() {
        fun porImporte(pesos: Double, propina: Int? = null, tope: Double = 110.0) = importeParaLaTerminal(false, pesos, propina, tope, disponible = 110.0)
        assertEquals(ImporteParaLaTerminal(5000, null), porImporte(50.0))
        assertEquals(ImporteParaLaTerminal(10000, 0), porImporte(100.0, propina = 0, tope = 100.0))
        assertEquals(ImporteParaLaTerminal(10999, null), porImporte(109.99))
        assertNull("todo lo que queda abre completo, como siempre", porImporte(110.0))
        assertNull("sin escribir nada, igual", porImporte(0.0))
        assertNull("lo que no cabe no viaja", porImporte(100.01, propina = 0, tope = 100.0))
    }

    @Test
    fun `P1 D7 por productos viaja lo elegido mas la propina marcada`() {
        fun porProductos(pesos: Double, propina: Int?, todos: Boolean = false) =
            importeParaLaTerminal(true, pesos, propina, tope = 100.0, disponible = 110.0, todosLosProductos = todos)
        assertEquals(ImporteParaLaTerminal(4000, 0), porProductos(40.0, propina = 0))
        assertEquals(ImporteParaLaTerminal(5000, 1000), porProductos(40.0, propina = 1000))
        assertEquals("toda la venta, sin la propina del mesero", ImporteParaLaTerminal(10000, 0), porProductos(100.0, propina = 0))
        assertNull("toda la venta y su propina = completo", porProductos(100.0, propina = 1000))
        assertNull("van todos: el centavo del reparto de unidades no lo vuelve parcial", porProductos(99.99, propina = 1000, todos = true))
        assertEquals("falta uno de $0.01: es parcial", ImporteParaLaTerminal(10999, 1000), porProductos(99.99, propina = 1000))
        assertEquals("todos, pero la cuenta traía algo más", ImporteParaLaTerminal(9500, 1000), porProductos(85.0, propina = 1000, todos = true))
        assertNull("lo que se pagó entre varios cobros abre lo que alcance", porProductos(800.0, propina = 0))
    }

    @Test
    fun `P1 D7 lo que no vale no abre la terminal con otra cosa`() {
        fun noSeAbre(algo: Boolean, pesos: Double, varios: Boolean = false) = noSeAbreEnLaTerminal(algo, pesos, tope = 40.0, entreVariosCobros = varios)
        assertFalse("sin elegir nada abre completo, como siempre", noSeAbre(false, 0.0))
        assertFalse(noSeAbre(true, 40.0))
        assertTrue("sólo una cortesía, o «0»", noSeAbre(true, 0.0))
        assertTrue("más de lo que queda", noSeAbre(true, 60.0))
        assertFalse("se pagó entre varios cobros: de éste sale lo que alcance (D16)", noSeAbre(true, 60.0, varios = true))
        assertTrue(noSeAbre(true, 0.0, varios = true))
    }

    @Test
    fun `P1 D7 si la terminal no confirmo el importe lo dice y dice que hacer`() {
        val sinPropina = ImporteParaLaTerminal(5000, 0)
        assertTrue(textoAbiertaEnLaTerminal(sinPropina, 5000).startsWith("Abierta en la terminal con $50.00. Falta que la confirmen ahí"))
        listOf(null, 11000).forEach { abrioCon ->
            assertEquals(
                "Ojo: la terminal no confirmó el importe. Si ahí ves este cobro, antes de confirmar enciende «Reembolso parcial», escribe $50.00 y quita " +
                    "«Incluir propina en el reembolso». Si no ves el cobro o esa opción, no confirmes nada. Hasta que lo confirmen con la tarjeta no se " +
                    "ha reembolsado nada.",
                textoAbiertaEnLaTerminal(sinPropina, abrioCon),
            )
        }
        assertFalse(textoAbiertaEnLaTerminal(ImporteParaLaTerminal(5000, null), null).contains("propina"))
        assertTrue(textoAbiertaEnLaTerminal(null, null).startsWith("Abierta en la terminal. Falta que la confirmen ahí"))
    }

    // La versión anterior sólo reparte la propina en proporción o no la toca, y lo segundo sólo en el primer reembolso del cobro.
    @Test
    fun `P1 D7 lo que una terminal vieja no puede repetir igual no se manda a escribir`() {
        fun texto(propina: Int?, ya: Boolean = false, queda: Boolean = true) =
            textoAbiertaEnLaTerminal(ImporteParaLaTerminal(5000, propina), abrioCon = 11000, yaSeDevolvioParte = ya, quedaPropina = queda)
        listOf(texto(1000), texto(1000, ya = true), texto(0, ya = true)).forEach {
            assertTrue(it, it.contains("No confirmes nada ahí: actualiza la app de la terminal"))
            assertFalse(it, it.contains("escribe"))
        }
        listOf(texto(null), texto(null, ya = true), texto(0, ya = true, queda = false)).forEach {
            assertTrue(it, it.contains("«Reembolso parcial» y escribe $50.00. Si no ves el cobro o esa opción, no confirmes nada."))
            assertFalse("esa casilla allá ya no sale", it.contains("propina"))
        }
    }

    /** Codex r1 #5: sin respuesta, una terminal vieja pudo abrir con el total y nadie lo decía. */
    @Test
    fun `P1 D7 sin respuesta se dice con que importe se puede confirmar alla`() {
        fun texto(propina: Int?, tiene: Boolean = true) = textoSinConfirmarEnLaTerminal(ImporteParaLaTerminal(5000, propina), tiene)
        assertEquals(
            "No se pudo confirmar que el reembolso se abrió. Revisa la terminal antes de volver a enviarlo. Si ahí está abierto, confírmalo sólo si dice " +
                "$50.00 y «Es el importe que se eligió en la caja. La propina no se reembolsa.»",
            texto(0),
        )
        // Codex r2 #3: el mismo importe con otro reparto seguía abierto allá, y con la frase corta se podía confirmar.
        assertTrue(texto(null), texto(null).endsWith("«Es el importe que se eligió en la caja. Incluye la propina.»"))
        assertTrue(texto(1000), texto(1000).endsWith("«Es el importe que se eligió en la caja, con $10.00 de propina.»"))
        assertTrue(texto(null, tiene = false), texto(null, tiene = false).endsWith("«Es el importe que se eligió en la caja.»"))
        assertFalse("con todo el cobro no hay importe que comparar", textoSinConfirmarEnLaTerminal(null, true).contains("confírmalo"))
    }

    @Test
    fun `D5 las existencias solo regresan solas si en la terminal se devuelve toda la venta`() {
        val solas = "Si lo abres en la terminal, al terminar todo regresa solo al inventario, lo marques o no."
        val aMano = "Si lo abres en la terminal, lo que marques aquí no regresa solo: súmalo después en Inventario."
        assertEquals(aMano, avisoDeExistenciasEnLaTerminal(false, 100.0, 300.0))
        assertEquals(solas, avisoDeExistenciasEnLaTerminal(false, 300.0, 300.0))
        // La suma de los renglones puede quedar uno o dos centavos abajo: la terminal abre con todo lo que queda.
        assertEquals(solas, avisoDeExistenciasEnLaTerminal(false, 299.98, 300.0))
        // Con otro cobro en la cuenta, devolver éste completo no es devolver la venta.
        assertEquals(aMano, avisoDeExistenciasEnLaTerminal(true, 300.0, 300.0))
    }
}
