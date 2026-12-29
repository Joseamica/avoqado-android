package com.avoqado.pos.payment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * D12 (T12b): el cableado Compose que no se puede probar sin arnés de UI (este módulo no tiene pruebas Compose ni Robolectric),
 * fijado sobre el texto fuente al estilo de `RecargaDeLaMismaCuentaR5Test`. Las reglas que decide cada cable tienen su prueba pura
 * en `PedidoSinRedTest` y `CobroDeCuentaSinRedTest`.
 */
class CableadoDelCobroAbiertoTest {
    private fun fuente(ruta: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var codigo: String? = null
        while (dir != null && codigo == null) {
            File(dir, ruta).takeIf { it.isFile }?.let { codigo = it.readText() }
            dir = dir.parentFile
        }
        return requireNotNull(codigo) { "no encontré $ruta" }.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""//[^\n]*"""), "").replace(Regex("""\s+"""), "")
    }

    private val cobro by lazy { fuente("app/src/main/java/com/avoqado/pos/payment/presentation/CobroDeCuentaScreen.kt") }
    private val pedidos by lazy { fuente("app/src/main/java/com/avoqado/pos/orders/presentation/OrdersScreen.kt") }
    private fun String.veces(texto: String) = windowed(texto.length).count { it == texto }

    /** M-n1: lo que arregla I1 es que los dos cobros se pinten ANTES de la salida temprana de las acciones. */
    @Test fun `los dos cobros abiertos van antes de la salida temprana`() {
        val salida = cobro.indexOf("if(!pinta.acciones)return")
        assertTrue(salida > 0)
        assertTrue(cobro.indexOf("if(pinta.cobroEnLinea)") in 0 until salida)
        assertTrue(cobro.indexOf("pinta.cobroSinRed?.let") in 0 until salida)
    }

    /** M-n2: al cerrar el cobro en línea se vuelve a pedir la OFERTA (que también recarga), no sólo la cuenta. */
    @Test fun `al cerrar el cobro en linea se refresca la oferta`() {
        val enLinea = cobro.substring(cobro.indexOf("if(pinta.cobroEnLinea)"), cobro.indexOf("pinta.cobroSinRed?.let"))
        assertTrue(enLinea.contains("scope.launch{if(enLinea)viewModel.ofertaParaCobrar(order.id,cuentaDelCarrito()==order.id)}"))
        assertFalse(enLinea.contains("viewModel.cargar("))
    }

    /**
     * hz:86fd7984:D2: el cobro de «Cuentas» y «Pedidos» lleva a la clienta LIGADA, congelada con el carrito: es llave del arranque del
     * cobro, y una relectura de la cuenta con el cobro abierto lo reiniciaría encima del recibo. Va la ligada, no la etiqueta: una cuenta
     * que sólo tiene un nombre escrito sigue ofreciendo «Agregar cliente».
     */
    @Test fun `el cobro de la cuenta lleva a su clienta ligada y congelada`() {
        val enLinea = cobro.substring(cobro.indexOf("valcart=carritoDelSaldo(cuenta.id,cents,"), cobro.indexOf("privatefunCobroDesdeLaCopia("))
        assertTrue(enLinea.contains("valclienta=remember(cuenta.id,cents){cuenta.customerId?.takeIf{it.isNotBlank()}tocuenta.clientaLigada()}"))
        assertTrue(enLinea.contains("preselectedCustomerId=clienta.first,preselectedCustomerName=clienta.second,"))
        assertFalse(enLinea.contains("nombreParaElCobro"))
    }

    @Test fun `el cobro del pedido en linea lleva a la clienta congelada en el cobro`() {
        val pantalla = fuente("app/src/main/java/com/avoqado/pos/onlineorders/presentation/OnlineOrdersScreen.kt")
        assertTrue(pantalla.contains("preselectedCustomerId=cobro.cliente?.id,preselectedCustomerName=cobro.cliente?.nombre,"))
    }

    /** hz:86fd7984:D1: una venta pagada COMPLETA con saldo cuenta su sugerencia antes de salir; un abono no. */
    @Test fun `la venta sugerida cuenta al pagarse completa con saldo`() {
        val caja = fuente("app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt")
        val conSaldo = caja.substring(caja.indexOf("if(completion.conSaldo){")).substringBefore("return@PaymentFlowScreen")
        assertTrue(conSaldo.contains("if(completion.remainingBalanceCents==0)completion.orderId?.let{upsellViewModel.onOrderPaid(it)}"))
    }

    /** O2 y O3: el cobro con la copia sobrevive a reconstruir la Activity, y su revalidación compara el saldo del carrito. */
    @Test fun `el cobro con la copia se guarda y revalida con el saldo del carrito`() {
        assertTrue(cobro.contains("varcobroSinRedbyrememberSaveable(order.id){mutableStateOf<Int?>(null)}"))
        assertTrue(cobro.contains("antesDeRecibirEfectivo={viewModel.revalidarCobroSinRed(orderId,cents)}"))
    }

    /** Final fix ronda 2 (menor 1): el pedido de la copia con red tiene «Reintentar», y los DOS anfitriones lo cablean a `refrescarDetalle`. */
    @Test fun `el pedido de la copia con red tiene Reintentar en teléfono y tableta`() {
        assertEquals(2, pedidos.veces("onReintentarDetalle={viewModel.refrescarDetalle(pedido.id)},"))
        assertTrue(cobro.contains("elseif(ofreceReintentarDetalle(order,enLinea))TextButton(onClick=onReintentar){Text(TextosDeTarjetas.REINTENTAR)}"))
    }

    /**
     * Final fix (M-a): el cobro con la copia SIEMPRE vuelve ABIERTA (nunca «Pagada»); el anfitrión no lee el cierre: suelta el candado,
     * vuelve a decidir con la copia y recarga la cuenta (`alVolverDelCobroSinRed`).
     */
    @Test fun `el cobro con la copia vuelve siempre ABIERTA y el anfitrion vuelve a decidir`() {
        val desdeLaCopia = cobro.substring(cobro.indexOf("privatefunCobroDesdeLaCopia("), cobro.indexOf("privatefunCobrarCuentaSinRed("))
        assertFalse(desdeLaCopia.contains("CierreDeCuenta.PAGADA"))
        assertFalse(cobro.contains("cierreDelCobroDesdeLaCopia"))
        assertTrue(desdeLaCopia.contains("onSalir(CierreDeCuenta.ABIERTA)"))
        assertTrue(desdeLaCopia.contains("onPaymentCommitted={}"))
        val anfitrion = cobro.substring(cobro.indexOf("pinta.cobroSinRed?.let"), cobro.indexOf("if(!pinta.acciones)return"))
        assertTrue(anfitrion.contains("viewModel.alVolverDelCobroSinRed(order.id)"))
    }

    /**
     * Puntos 1 y 2: la lista enseña el aviso del repositorio (copia, búsqueda sin red o servidor), y vacía no dice «No hay pedidos».
     * D6: filas y aviso salen de UNA lectura (`viewModel.lista`), la que aplica la regla de lo elegido.
     */
    @Test fun `la lista ensena el aviso del repositorio`() {
        assertTrue(pedidos.contains("vallistabyviewModel.lista.collectAsState()"))
        assertTrue(pedidos.contains("valorders=lista.filas"))
        assertTrue(pedidos.contains("valavisoDeLaLista=lista.aviso"))
        assertTrue(pedidos.contains("orders.isEmpty()->if(avisoDeLaLista==null)OrdersEmptyState()"))
        assertFalse("el texto ya no se arma aquí", pedidos.contains("copiaVistaA"))
    }

    /** Punto 4 y O1: los DOS anfitriones del detalle (teléfono y tableta) llevan la guarda del cobro abierto. */
    @Test fun `teléfono y tableta no desmontan un cobro abierto`() {
        assertEquals(2, pedidos.veces("valcobrandobycom.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.collectAsState()"))
        assertEquals(2, pedidos.veces("valultimo=ultimoDetalleVisto(selectedOrder)"))
        assertEquals(2, pedidos.veces("selectedOrder,errorMessage,cobrando,ultimo)"))
        assertEquals(2, pedidos.veces("if(vaACuentaDeTarjetas(pedido,cobrando))"))
        assertEquals(0, pedidos.veces("if(pedido.esCuentaDeTarjetas"))
        assertEquals(2, pedidos.veces("avisoSinRed=errorMessage.takeIf{detalleDeLaCopia!=null||pedido!==selectedOrder}"))
    }

    /** Final fix (F3): en los DOS anfitriones la copia sólo cobra mientras el pedido está sin red (con el servidor contestando, sólo se ve). */
    @Test fun `teléfono y tableta sólo cobran con la copia mientras el pedido está sin red`() {
        assertEquals(2, pedidos.veces("copia=copiaParaCobrar(detalleDeLaCopia,detalleSinRed),"))
        assertEquals(0, pedidos.veces("copia=detalleDeLaCopia,"))
        assertEquals(2, pedidos.veces("valdetalleSinRedbyviewModel.detalleSinRed.collectAsState()"))
    }

    /** hz:fb02e3e1:D6: sin este cable el carrito no sabe que la cocina ya tiene todo, y la segunda parte vuelve a mandar la comanda. */
    @Test fun `el cobro le dice al carrito que la comanda ya salio`() {
        val pantalla = fuente("app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt")
        assertTrue(pantalla.contains("comandaMandada=completion.comandaMandada,"))
    }

    /**
     * hz:f240839f:D15: en «Cobrar» nunca se cobra una mesa. Con «¿hay una mesa cobrándose?», la mesa de otra cuenta, pegada, le quitaba su
     * orden a la venta y el resto salía como venta aparte: al abrir el cobro (F12), al confirmar el abono y al dividir.
     */
    @Test fun `la venta de Cobrar conserva su orden aunque haya otra mesa pegada`() {
        val pantalla = fuente("app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt")
        assertFalse(pantalla.contains("TableSession.Mode.PAYING"))
        val abrir = pantalla.substringAfter("funproceedToPayment(")
        val suelta = abrir.indexOf("cartViewModel.consumePendingTableCobrar()")
        assertTrue(suelta in 0 until abrir.indexOf("cartViewModel.resolvePendingSplitOrderForCharge()"))
        val delCobro = pantalla.substringAfter("onPaymentCommitted={completion->")
        assertTrue(delCobro.contains("takeIf{!paymentFlowViewModel.cobroDeMesa&&completion.remainingBalanceCents>0}"))
    }

    /** hz:f240839f:D18 (Codex r2 #2): al cambiar de pestaña, F12 todavía entraba en la «Cobrar» que se va y soltaba la mesa que se cobra en «Mesas». */
    @Test fun `F12 no cobra en la Cobrar que se va`() {
        val pantalla = fuente("app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt")
        val f12 = pantalla.substringAfter("AtajoDeTeclado(Key.F12,").substringBefore("AtajoDeTeclado(")
        assertTrue(f12.contains("&&!seVa,")&&pantalla.contains("LifecycleResumeEffect(Unit){seVa=false;onPauseOrDispose{seVa=true}}"))
    }

    /** …y «Dividir la cuenta» no sobrevive a pasar a otra cuenta: «En partes iguales» cobraba la otra (Codex r6 #1). */
    @Test fun `Dividir la cuenta se cierra al cambiar de cuenta`() {
        val mesa = fuente("app/src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt")
        assertTrue(mesa.contains("AlCambiarDeCuenta(viewModel){session=it.sesion;showSplitModes=false;if(it.cobrar)firePagar()}"))
        // …y ni ese último toque ni «Pagar» cobran otra que la que se ve (Codex r7 #1).
        assertTrue(mesa.contains("valvale=showSplitModes&&viewModel.esLaCuentaALaVista(session)"))
        assertTrue(mesa.contains("onPartesIguales={alElegir{cobrarLaMesa(viewModel){firePartesIguales()}}}"))
        assertTrue(mesa.contains("funfirePagar(){if(viewModel.esLaCuentaALaVista(session))cobrarLaMesa(viewModel){abrirElCobro()}}"))
        // …ni un toque que atraviesa el cambio, en teléfono y tableta (Codex r8 #1).
        assertTrue(mesa.contains("valcambiandoDeCuenta=cambiaraDeCuenta||activa?.idsDeLaOrden?.none{itinactive.idsDeLaOrden}==true"))
        assertEquals(2, mesa.veces("cambiandoDeCuenta=cambiandoDeCuenta,"))
    }

    /** …y el aviso de cuenta cerrada no abre «Ver cuenta» al salir de la mesa por gusto («Guardar», «Listo»). */
    @Test fun `la cuenta cerrada se avisa en el telefono, pero no al salir de la mesa`() {
        val mesa = fuente("app/src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt")
        assertTrue(mesa.contains("if(activa==null&&!showPayment&&!exited){showPhoneCheck=true;viewModel.showBlockedReason(CUENTA_CERRADA)}"))
    }

    /** hz:f240839f:D18: sin su mesa, el cobro abierto en «Mesas» entraba como venta suelta. Una sola lectura decide. */
    @Test fun `el cobro de una mesa no arranca sin ella`() {
        val flujo = fuente("app/src/main/java/com/avoqado/pos/payment/presentation/PaymentFlowScreen.kt")
        val puerta = flujo.indexOf("if(!viewModel.pasaLaPuertaDeLaCaja(aperturaDelCobro))return@LaunchedEffect")
        val mesa = flujo.indexOf("valmesa=if(cobroDesdeMesa)viewModel.mesaPorCobrar()?:run{onCancel();return@LaunchedEffect}elsenull")
        val arranque = flujo.indexOf("viewModel.startPaymentFlow(")
        assertTrue(puerta in 0 until mesa && mesa < arranque)
        assertTrue("con la misma lectura", flujo.substring(arranque).substringBefore("aperturaIniciada=true").contains("mesa=mesa,"))
    }
}
