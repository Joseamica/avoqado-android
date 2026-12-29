package com.avoqado.pos.tables.presentation

import com.avoqado.pos.payment.data.model.ColaDelCobro
import com.avoqado.pos.payment.presentation.PaymentCompletion
import com.avoqado.pos.payment.presentation.SplitConfig
import com.avoqado.pos.payment.presentation.SplitType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * D61 (13-nov): en una MESA, girar el aparato (o cambiar el tema o el tamaño de letra) recrea la Activity. El estado del cobro
 * abierto era `remember`: la pantalla de cobro DESAPARECÍA mientras su `PaymentFlowViewModel` seguía cobrando, el cajero veía la
 * cuenta otra vez y «Pagar» abría OTRO cobro de la misma mesa; y la sesión quedaba en PAYING. `rememberSaveable` no basta: en la
 * N86 girar cambia el árbol de teléfono por el de tableta (Codex r1 #1). Ahora vive en el ViewModel de la mesa ([CobroDeLaMesa]).
 *
 * El módulo no tiene Robolectric ni `compose.ui.test` (ver `CobroAnteriorResueltoGuardTest`): aquí se prueba lo puro (la apertura,
 * la salida tras el recibo) y, mirando el código fuente, que la pantalla toma el cobro del ViewModel, le pasa su apertura al flujo
 * y que ninguna salida del cobro se salta `cerrarCobro()`. Que la pantalla SIGA tras girar se prueba en el aparato.
 */
class CobroDeMesaAlGirarTest {

    @Test
    fun `abrir el cobro da una apertura nueva y la conserva mientras sigue abierto`() {
        val cobro = CobroDeLaMesa()
        assertFalse(cobro.abierto)
        cobro.abrir()
        val primera = cobro.apertura
        assertNotNull(primera)
        assertTrue(cobro.abierto)
        // Recrear la Activity no toca el ViewModel: la pantalla nueva lee la MISMA apertura y el flujo sigue su cobro.
        cobro.semillaCents = 4500
        cobro.reparto = SplitConfig(type = SplitType.EQUAL_PARTS, numberOfParts = 3)
        assertEquals(primera, cobro.apertura)
        // Cerrar y volver a abrir es OTRO cobro: apertura nueva (el flujo arranca de cero, como al tocar «Pagar»).
        cobro.abierto = false
        cobro.abrir()
        assertNotEquals(primera, cobro.apertura)
    }

    @Test
    fun `la mesa recuerda cuantas personas faltan, solo en su cuenta, hasta que se cobra de otra forma`() {
        val cobro = CobroDeLaMesa()
        val parte = PaymentCompletion(splitType = "EQUALPARTS", remainingBalanceCents = 30000, orderId = "o1", personasQueFaltan = 3)
        assertEquals(null, cobro.personasQueFaltan(setOf("o1"), 30000))
        cobro.anotarPago(parte)
        cobro.anotarPago(parte) // el aviso del mismo cobro repetido no baja a nadie
        cobro.ultimoPago = null // cerrar el recibo
        assertEquals(3, cobro.personasQueFaltan(setOf("o1"), 30000))
        assertEquals("abierta sin red: la cuenta conserva su id local", 3, cobro.personasQueFaltan(setOf("real", "o1"), 30000))
        assertEquals("pidieron algo más: se vuelve a preguntar", null, cobro.personasQueFaltan(setOf("o1"), 35000))
        assertEquals("otra caja cobró de la misma cuenta", null, cobro.personasQueFaltan(setOf("o1"), 20000))
        assertEquals("otra cuenta de la mesa", null, cobro.personasQueFaltan(setOf("o2"), 30000))
        cobro.anotarPago(PaymentCompletion(splitType = "FULLPAYMENT", remainingBalanceCents = 30000, orderId = "o1", saldoConfirmado = false))
        assertEquals("salir con una tarjeta sin confirmar no borra el reparto", 3, cobro.personasQueFaltan(setOf("o1"), 30000))
        cobro.anotarPago(parte.copy(splitType = "CUSTOMAMOUNT", personasQueFaltan = null))
        assertEquals(null, cobro.personasQueFaltan(setOf("o1"), 30000))
    }

    @Test
    fun `tras el recibo sin cobro confirmado la mesa se cierra por cerrarCobro (no queda en PAYING)`() {
        assertEquals(PasoTrasCobrar.Cerrar, siguientePasoTrasCobrar(null))
    }

    @Test
    fun `tras el recibo con resto la mesa vuelve a la cuenta y sin resto regresa al plano`() {
        val parcial = PaymentCompletion(splitType = "CUSTOMAMOUNT", remainingBalanceCents = 2500)
        assertEquals(PasoTrasCobrar.Cerrar, siguientePasoTrasCobrar(parcial))
        assertEquals(PasoTrasCobrar.Salir, siguientePasoTrasCobrar(parcial.copy(remainingBalanceCents = 0)))
    }

    // hz:14c40593:D11: la cola confirmó el pago completo y ya cerró la mesa. Sin esto no se anotaba el cobro: la mesa seguía en pantalla con «Pagar».
    @Test
    fun `el cobro completo de una mesa que ya se dio por terminada sigue siendo de esta pantalla`() {
        val completo = PaymentCompletion(splitType = "FULLPAYMENT", remainingBalanceCents = 0, orderId = "o1", saldoConfirmado = true)
        assertFalse(completo.esDeOtraCuenta(null))
        assertFalse(completo.esDeOtraCuenta("o1"))
        assertTrue("ya se abrió otra cuenta", completo.esDeOtraCuenta("o2"))
        assertTrue("con saldo, la mesa tiene que seguir activa", completo.copy(remainingBalanceCents = 100).esDeOtraCuenta(null))
    }

    @Test
    fun `el cobro completo anterior conserva su liberacion en cola y el mixto espera confirmacion`() {
        val pago = PaymentCompletion(splitType = "FULLPAYMENT", remainingBalanceCents = 0, colaDelCobro = ColaDelCobro.Outbox("pago"))
        assertTrue(pago.liquidaLaMesa())
        assertFalse(pago.copy(saldoConfirmado = false).liquidaLaMesa())
        assertFalse(pago.copy(saldoConfirmado = true).liquidaLaMesa())
        assertTrue(pago.copy(saldoConfirmado = true, colaDelCobro = null).liquidaLaMesa())
    }

    @Test
    fun `el estado del cobro de la mesa vive en el ViewModel y el flujo recibe su apertura`() {
        val pantalla = sinComentarios(leerFuente(PANTALLA))
        val campos = mapOf("showPayment" to "abierto", "paymentSeedCents" to "semillaCents", "pendingSplitConfig" to "reparto",
            "ultimoPago" to "ultimoPago", "showSplitImporte" to "dividiendo",
            "previousChargeNotice" to "avisoCobroAnterior")
        for ((variable, campo) in campos) {
            assertTrue("$variable de la mesa no sale del ViewModel: girar el aparato lo pierde a media venta",
                Regex("""var\s+$variable\s+by\s+cobroDeLaMesa::$campo\b""").containsMatchIn(pantalla))
        }
        assertFalse("la mesa volvió a guardar el cobro confirmado en un remember (girar lo pierde)",
            pantalla.contains("committedPaymentCompletion"))
        val plana = pantalla.replace(Regex("""\s+"""), " ")
        assertFalse("el cobro se abre sin apertura nueva: usa cobroDeLaMesa.abrir()", plana.contains("showPayment = true"))
        assertEquals("el cobro se abre en dos lugares («Pagar» y «Dividir importe»)", 2,
            Regex("""cobroDeLaMesa\.abrir\(\)""").findAll(plana).count())
        assertTrue("la pantalla no toma la apertura del ViewModel",
            plana.contains("val aperturaActiva = cobroDeLaMesa.apertura"))
        assertTrue("PaymentFlowScreen no recibe la apertura del ViewModel: tras girar arrancaría otro cobro",
            plana.contains("apertura = aperturaActiva,"))
        assertTrue("el ViewModel de la mesa no guarda el cobro",
            sinComentarios(leerFuente(VIEW_MODEL)).contains("val cobroDeLaMesa = CobroDeLaMesa()"))
    }

    @Test
    fun `Dividir usa los 600 confirmados despues de preparar 1000 aunque haya propina pendiente`() {
        val flujo = sinComentarios(leerFuente(FLUJO))
            .substringAfter("onSplitImporte = onSplitImporte").substringBefore("conductaDeSaldo =")
        assertTrue(
            "Dividir recibe lo que falta segun el servidor, sin la propina por cobrar del selector",
            Regex("""estadoDeLaCuenta\.value\s*\?\.takeIf\s*\{\s*it\.admitePagoMixto\s*\}\s*\?\.faltaCents""").containsMatchIn(flujo),
        )
        assertTrue("El saldo confirmado debe viajar al anfitrion", flujo.contains("dividir(saldoConfirmadoCents, paymentContext.tipCents)"))

        val mesa = sinComentarios(leerFuente(PANTALLA))
        val abrir = mesa.substringAfter("onSplitImporte =").substringBefore("showSplitImporte = true")
        assertTrue(
            "Los 600 confirmados deben reemplazar la semilla de 1000 antes de abrir Dividir",
            Regex("""saldoConfirmadoCents\?\.let\s*\{\s*paymentSeedCents\s*=\s*it\s*\}""").containsMatchIn(abrir),
        )
        val hoja = mesa.substringAfter("if (showSplitImporte)").substringBefore("onConfirm =")
        assertTrue(hoja.contains("totalCents = paymentSeedCents"))
        // hz:08ce1314:D1 (visto en la tablet): con la foto `session`, una cuenta recién abierta no reconocía su propio cobro.
        assertTrue("las personas que faltan se buscan con la sesión viva, no con la foto de la pantalla",
            hoja.contains("personasQueFaltan(viewModel.tableSession.current()?.idsDeLaOrden"))
    }

    /** hz:14c40593:D13. Sin red la propina del cobro abierto no está en el disco: la hoja la recibe de él. */
    @Test
    fun `Dividir dice la propina que quita y la quita al confirmar`() {
        val mesa = sinComentarios(leerFuente(PANTALLA)).replace(Regex("""\s+"""), " ")
        assertTrue("la del cobro abierto llega a la hoja", mesa.contains("cobroDeLaMesa.propinaDelCobro = propinaCents"))
        assertTrue("sin cobro abierto no se queda la del anterior", mesa.contains("cobroDeLaMesa.propinaDelCobro = 0"))
        val hoja = mesa.substringAfter("if (showSplitImporte)").substringBefore("if (showPayment)")
        assertTrue(hoja.contains("propinaQueSeQuitaCents = remember { maxOf(viewModel.propinaSinCobrar(), cobroDeLaMesa.propinaDelCobro) }"))
        assertTrue(hoja.contains("onConfirm = { config -> viewModel.olvidarPropinaAlDividir()"))
    }

    /** H46: el «Por producto» del cobro enseñaba un solo renglón, «Cuenta Mesa N», y no separaba nada. Que la hoja lo llame: `SplitCheckDialogTest`. */
    @Test
    fun `Por producto en el cobro de una mesa cierra el cobro y abre Separar en otra cuenta`() {
        val hoja = sinComentarios(leerFuente(PANTALLA)).replace(Regex("""\s+"""), " ").substringAfter("if (showSplitImporte)").substringBefore("onConfirm =")
        assertTrue("sin cerrar el cobro la mesa se queda en PAYING", hoja.contains("onPorProducto = { cerrarCobro() showSplitCheckDialog = true }"))
        assertTrue("en gris con la misma razón que «Dividir la cuenta»", hoja.contains("?: separarEnGris,"))
        assertTrue("un cobro hecho en esta misma pantalla todavía no está en la cuenta leída",
            hoja.contains("porProductoApagado = YA_TIENE_UN_COBRO.takeIf { cobroDeLaMesa.yaCobroUnaParte("))
    }

    @Test
    fun `tras cobrar una parte la mesa sabe que ya no se separa, y se le olvida si ese cobro se devuelve`() {
        val cobro = CobroDeLaMesa()
        assertFalse(cobro.yaCobroUnaParte(setOf("o1"), 24750))
        cobro.anotarPago(PaymentCompletion(splitType = "FULLPAYMENT", remainingBalanceCents = 14750, orderId = "o1", saldoConfirmado = true))
        assertTrue(cobro.yaCobroUnaParte(setOf("o1"), 14750))
        assertFalse("otra cuenta de la mesa", cobro.yaCobroUnaParte(setOf("o2"), 14750))
        assertFalse("se devolvió: vuelve a deber todo", cobro.yaCobroUnaParte(setOf("o1"), 24750))
    }

    @Test
    fun `D7 v22 r23 #2 - Dividir importe anula los toques pendientes sólo si el anfitrión sale del cobro`() {
        val plano = { ruta: String -> sinComentarios(leerFuente(ruta)).replace(Regex("""\s+"""), " ") }
        val flujo = plano(FLUJO)
        assertTrue(flujo.contains("viewModel.cerrarEntradaDePagoMixto(aperturaDelCobro, anular = false)"))
        assertTrue(flujo.contains("if (dividir(saldoConfirmadoCents, paymentContext.tipCents)) viewModel.anularToquesPendientes()"))
        assertTrue("sin conexión, el mostrador no sale", plano(CHECKOUT).contains("cartViewModel.detenerDividirSinConexion()) return@onSplitImporte false"))
        assertTrue("la mesa dice que salió", plano(PANTALLA).contains("showSplitImporte = true true }"))
    }

    @Test
    fun `un Dividir de antes del giro no cierra la apertura restaurada`() {
        val flujo = sinComentarios(leerFuente(FLUJO))
        val dividir = flujo.substringAfter("abrirDividir@{").substringBefore("if (dividir(")
        // 175d80ef: el guardia también exige la misma fase del cobro (`toqueDeLaFaseVigente` incluye `toqueDelCobroVigente`).
        val guarda = listOf("if (!toqueDelCobroVigente()) return@abrirDividir", "if (!toqueDeLaFaseVigente(currentState)) return@abrirDividir")
            .map { dividir.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: -1
        assertTrue("El toque debe verificar su pantalla y apertura antes de cerrar el selector",
            guarda >= 0 && guarda < dividir.indexOf("cerrarEntradaDePagoMixto("))
    }

    @Test
    fun `la mesa descarta Dividir de la pantalla anterior antes de abrir la hoja`() {
        val mesa = sinComentarios(leerFuente(PANTALLA))
        val dividir = mesa.substringAfter("onSplitImporte = dividir@{").substringBefore("paymentSeedCents = it")
        assertTrue("La hoja debe exigir la misma pantalla viva y la misma apertura que recibió el toque",
            dividir.contains("!pantallaViva.get()") && dividir.contains("cobroDeLaMesa.apertura != aperturaActiva"))
    }

    @Test
    fun `los botones de lectura solo actuan sobre la pantalla apertura y lectura que los mostraron`() {
        val flujo = sinComentarios(leerFuente(FLUJO)).replace(Regex("""\s+"""), " ")
        assertTrue("Al girar se cancela el alcance de la pantalla anterior aunque la apertura sobreviva",
            flujo.contains("val alcanceDelCancelar = rememberCoroutineScope()") &&
                flujo.contains("alcanceDelCancelar.isActive && viewModel.esElCobroEnCurso(aperturaDelCobro)"))
        val lectura = flujo.substringAfter("is PaymentFlowState.LeyendoLaCuenta ->").substringBefore("is PaymentFlowState.CollectingTip")
        assertTrue(lectura.contains("toqueDelCobroVigente() && viewModel.state.value === currentState"))
        assertTrue(lectura.contains("onRetry = { if (lecturaVigente()) viewModel.retry() }"))
        assertTrue(lectura.contains("onClose = { if (lecturaVigente()) viewModel.salirDeLaLecturaMixta() }"))
        assertTrue("La impresión se admite sólo desde la lectura que mostró ese comprobante",
            lectura.contains("onImprimir = { paymentId -> if (lecturaVigente()) viewModel.imprimirComprobanteDeTarjeta(paymentId) }"))
    }

    @Test
    fun `los botones del aviso generico de red de mesa comprueban su apertura`() {
        val flujo = sinComentarios(leerFuente(FLUJO)).replace(Regex("""\s+"""), " ")
        val error = flujo.substringAfter("is PaymentFlowState.Error ->").substringBefore("is PaymentFlowState.Undetermined ->")
        assertTrue("El candado sólo aplica a fallos de red desde el flujo de mesa",
            error.contains("val falloDeRedDeMesa = habilitarPagoMixtoDeMesa &&") &&
                error.contains("fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.NETWORK"))
        assertTrue("El aviso genérico de red de mesa conserva su apertura y su propio estado",
            error.contains("!falloDeRedDeMesa || toqueDelCobroVigente() && viewModel.state.value == currentState"))
        assertTrue(error.contains("onRetry = { if (errorVigente()) viewModel.retry() }"))
        assertTrue(error.contains("onCancel = { if (errorVigente()) viewModel.cancelarVenta() }"))
    }

    @Test
    fun `los botones de comprobante en selector y recibo descartan toques de otra pantalla o apertura`() {
        val flujo = sinComentarios(leerFuente(FLUJO)).replace(Regex("""\s+"""), " ")
        assertTrue(flujo.contains("fun imprimirComprobanteDelCobro(paymentId: String) { " +
            "if (toqueDelCobroVigente()) viewModel.imprimirComprobanteDeTarjeta(paymentId) }"))
        assertEquals(2, Regex("""onImprimirComprobante\s*=\s*::imprimirComprobanteDelCobro""").findAll(flujo).count())
        assertFalse(flujo.contains("viewModel::imprimirComprobanteDeTarjeta"))
    }

    @Test
    fun `Ver cuenta se cierra al perder su apertura mixta antes de mostrar los productos del flujo legado`() {
        val formas = sinComentarios(leerFuente(FORMAS)).replace(Regex("""\s+"""), " ")
        assertTrue("La hoja mixta se debe cerrar en la misma composición que deja de mostrar la cuenta verificada",
            formas.contains("var showItemsSheet by remember(pagoMixto?.apertura) { mutableStateOf(false) }"))
    }

    @Test
    fun `toda salida del cobro de la mesa pasa por cerrarCobro`() {
        val codigo = sinComentarios(leerFuente(PANTALLA)).replace(Regex("""\s+"""), " ")
        // En pantalla sólo la salida al plano y el paso a «Dividir importe» bajan la bandera directamente.
        assertEquals("showPayment = false fuera de la salida al plano o «Dividir»", 2,
            Regex("""showPayment = false""").findAll(codigo).count())
        assertTrue("cancelar «Dividir importe» no regresa la mesa a ORDERING",
            codigo.contains("onDismiss = { cerrarCobro() }"))
        assertTrue("el cobro no usa siguientePasoTrasCobrar", codigo.contains("siguientePasoTrasCobrar("))
        assertTrue("cerrarCobro() de la composición que se fue al girar regresaría la sesión a ORDERING bajo el cobro restaurado",
            codigo.contains("fun cerrarCobro() { if (!pantallaViva.get()) return viewModel.cerrarCobroDeMesa()"))
    }

    /** Permisos 4e-5 (hz:1c2e2347:D7): las pruebas de `SigueElCobro` y `cobrarLaMesa` usan su propia pantalla; aquí, que la de verdad los llame. */
    @Test
    fun `los dos botones de cobrar pasan por la mesa ajena y la pantalla sigue el cobro en un solo lugar`() {
        val codigo = sinComentarios(leerFuente(PANTALLA)).replace(Regex("""\s+"""), " ")
        assertTrue("«Cobrar» se salta el PIN de la mesa de otro mesero",
            codigo.contains("fun firePagar() { if (viewModel.esLaCuentaALaVista(session)) cobrarLaMesa(viewModel) { abrirElCobro() } }"))
        assertEquals("teléfono y tableta", 2, Regex.fromLiteral("onPagar = { firePagar() }").findAll(codigo).count())
        assertTrue("«Partes iguales» de la ventana de dividir se salta el PIN de la mesa de otro mesero",
            codigo.contains("onPartesIguales = { alElegir { cobrarLaMesa(viewModel) { firePartesIguales() } } }"))
        assertEquals("su definición, su botón y `SigueElCobro`: otra puerta tiene que revisar de quién es la mesa", 3,
            Regex.fromLiteral("firePartesIguales()").findAll(codigo).count())
        assertEquals("sin ella el PIN no abre el cobro; dos lo abrirían dos veces", 1,
            Regex("""(?<!fun )SigueElCobro\(""").findAll(codigo).count())
    }

    @Test
    fun `la cortesía y los cobros por servicio de la pantalla llegan al ViewModel, que es quien pide el PIN`() {
        val codigo = sinComentarios(leerFuente(PANTALLA)).replace(Regex("""\s+"""), " ")
        for ((llamada, veces) in listOf("onCompWhole = { showWholeCortesia = viewModel.renglonesALaVista() }" to 2, "viewModel.compWholeCheck(reason, vistos)" to 1,
            "onCobrosServicio = { viewModel.loadServiceCharges(); showServiceCharges = true }" to 2, "onApply = { id -> viewModel.applyServiceCharge(id);" to 1,
            // La cuenta de AHORA: abierta sin internet cambia de id con la pantalla abierta, y la marca lleva el nuevo.
            "enCurso = cargoEnCurso?.removeSuffix(\":\${active.alDia(activa).orderId}\")" to 1,
            // hz:28d26371:D2: el ticket resta el cobro de la sesión VIVA (la foto de la pantalla lo trae en 0), y «Quitando…» no es «Aplicando…».
            "renglonesDelPapelSinRed(viewModel.tableSession.current()," to 1, "if (enCurso == QUITAR_POR_SINCRONIZAR + cobro.id) \"Quitando…\"" to 1)) {
            assertEquals(llamada, veces, Regex.fromLiteral(llamada).findAll(codigo).count())
        }
    }

    /** hz:14c40593:D14: con el id de cuando se abrió la pantalla el SERVIDOR contestaba 404, y la mesa no se habría cerrado. */
    @Test
    fun `«Regresar el saldo y cancelar» usa la cuenta de AHORA, no la de cuando se abrió la pantalla`() {
        val codigo = sinComentarios(leerFuente(PANTALLA)).replace(Regex("""\s+"""), " ")
        for (llamada in listOf("DialogoDeRegresoDeSaldo(active.alDia(activa).orderId, ", "viewModel.regresoDeSaldoConfirmado(active.alDia(activa).orderId)"))
            assertEquals(llamada, 1, Regex.fromLiteral(llamada).findAll(codigo).count())
        assertFalse("la foto conserva el id local de una cuenta que ya subió: que nada lo mande",
            Regex("""\(active\.orderId\b""").containsMatchIn(codigo))
    }

    private companion object {
        const val PANTALLA = "app/src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt"
        const val FLUJO = "app/src/main/java/com/avoqado/pos/payment/presentation/PaymentFlowScreen.kt"
        const val FORMAS = "app/src/main/java/com/avoqado/pos/payment/presentation/PaymentMethodSelectionScreen.kt"
        const val CHECKOUT = "app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt"
        const val VIEW_MODEL = "app/src/main/java/com/avoqado/pos/tables/presentation/TableOrderViewModel.kt"
    }

    private fun sinComentarios(codigo: String): String =
        codigo.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), " ").replace(Regex("""//[^\n]*"""), " ")

    /** El working dir de los tests es `app/` o la raíz del repo según cómo se invoque Gradle: se busca hacia arriba. */
    private fun leerFuente(rutaRelativa: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidato = File(dir, rutaRelativa)
            if (candidato.isFile) return candidato.readText()
            val sinModulo = File(dir, rutaRelativa.removePrefix("app/"))
            if (sinModulo.isFile) return sinModulo.readText()
            dir = dir.parentFile
        }
        throw AssertionError("No se encontró $rutaRelativa desde ${System.getProperty("user.dir")}")
    }
}
