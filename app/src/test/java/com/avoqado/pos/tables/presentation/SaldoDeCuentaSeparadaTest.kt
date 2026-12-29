package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_PENDING
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_REJECTED
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.EfectivoDelPedido
import com.avoqado.pos.payment.data.model.ColaDelCobro
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.presentation.PaymentCompletion
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.sync.presentation.QuarantineViewModel
import com.avoqado.pos.tables.data.Aplicado
import com.avoqado.pos.tables.data.CuentaDeOrigen
import com.avoqado.pos.tables.data.CuentaSeparada
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.SaldoDeLaCuenta
import com.avoqado.pos.tables.data.SplitOrderData
import com.avoqado.pos.tables.data.SplitOrderResponse
import com.avoqado.pos.tables.data.SimpleSuccessResponse
import com.avoqado.pos.tables.data.TableOrder
import com.avoqado.pos.tables.data.TableOrderItem
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.TablesCapabilities
import com.avoqado.pos.tables.data.TablesResponse
import com.avoqado.pos.tables.domain.soloLaCuenta
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:14c40593:D4 · Cuánto debe cada cuenta separada sin internet: lo que dice el botón, con cuánto se abre el cobro y cuándo no se ofrece
 * ningún importe. Pantalla, repositorio y cola reales sobre la «Mesa 4» ([mesa4]): $247.50 = Tacos $118.80 + Refresco $39.60 + Pozole $89.10.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SaldoDeCuentaSeparadaTest : ConTabletaDePrueba() {
    private val faltaSuImporte = "Esta cuenta se separó sin internet y falta confirmar su importe: cóbrala cuando vuelva la conexión."
    private val hayCambios = "Esta mesa tiene cambios sin sincronizar: cóbrala cuando se sincronicen."
    private val sinConfirmar = "No se pudo confirmar el saldo de esta cuenta con el servidor. Revisa que haya internet y vuelve a intentarlo."
    private val yaPagada = "Esta cuenta ya está pagada: falta subirla. Se sube sola cuando vuelva la conexión; no la cobres otra vez."
    private val POSTRE = OrderDetailItem("i4", "p4", "Postre", 1, 50.0, 50.0, parteCents = 4950)

    // MARK: - Lo que lee y lo que toca el MESERO

    /** El botón de cobrar de la cuenta a la vista, con lo mismo que le da la pantalla. */
    private fun TableOrderViewModel.boton() = textoDePagar(motivoCobradaAqui, conImporte = saldoDeMesaConocido &&
        !cuentaSinNadaALaVista(cuentaCompletaAqui, check.value?.items.orEmpty().size, isLoadingCheck.value || hayMutacionEnVuelo), payableTotalCents)

    private fun TestScope.dice(pantalla: TableOrderViewModel, texto: String) {
        runCatching { esperarHasta("leer «$texto»") { pantalla.boton() == texto && !pantalla.isLoadingCheck.value } }
        assertEquals(texto, pantalla.boton())
    }

    /** Toca «Pagar» y cobra en efectivo lo que abre. null = no abrió; la razón queda en el aviso. */
    private suspend fun TestScope.cobrar(pantalla: TableOrderViewModel): Int? {
        if (!abreElCobro(pantalla)) return null
        val mesa = tablet.sesion.current()!!
        assertTrue("su efectivo va por la cola de Mesas", mesa.cobroSinRed)
        tablet.encolar("PAY_CASH", """{"${if (mesa.isProvisional) "localOrderId" else "orderId"}":"${mesa.orderId}","amountCents":${mesa.totalCents},"tipCents":0,"method":"CASH"}""")
        pantalla.cerrarCobroDeMesa()
        esperarHasta("cerrar el cobro") { !pantalla.isLoadingCheck.value }
        return mesa.totalCents
    }

    /** «Pagar» no abre nada y dice [motivo], y el botón no enseña ningún importe. */
    private suspend fun TestScope.enGris(pantalla: TableOrderViewModel, motivo: String) {
        assertNull(cobrar(pantalla))
        assertEquals(motivo, pantalla.blockedNotice.value)
        esperarHasta("terminar de leer") { !pantalla.isLoadingCheck.value }
        assertEquals("Pagar", pantalla.boton())
    }

    /** Separa [id] y contesta la llave de la cuenta nueva; la pantalla se queda en la original. */
    private fun TestScope.separada(pantalla: TableOrderViewModel, vararg id: String): String { assertNull(separar(pantalla, *id)); return nueva() }

    /** Sube la cola (null = la fila sigue esperando) hasta que quede como [cola], la app termine con las respuestas y la pantalla vuelva a leer. */
    private fun TestScope.sube(pantalla: TableOrderViewModel, vararg cola: String, contesta: (tipo: String, payload: JsonObject) -> SyncAck?) {
        val (lecturas, planos) = tablet.lecturas.get() to tablet.planos.get()
        tablet.sincronizar(contesta)
        esperarHasta("subir ${cola.toList()}") { tablet.enLaCola() == cola.toList() && tablet.planoAlDia(planos + 1) &&
            tablet.lecturas.get() > lecturas && !pantalla.isLoadingCheck.value }
    }

    /** La «Mesa 4» sin descuento ni servicio: cada producto vale su precio. */
    private fun sinAjustes() = mesa4(TACOS.copy(parteCents = 12000), REFRESCO.copy(parteCents = 4000), POZOLE.copy(parteCents = 9000), total = 250.0)
        .copy(discountAmount = 0.0, discounts = emptyList(), serviceChargeAmount = 0.0, serviceCharges = emptyList())
    private fun sinPartes() = mesa4(TACOS.copy(parteCents = null), REFRESCO.copy(parteCents = null), POZOLE.copy(parteCents = null))

    // MARK: - Cada quien paga lo suyo

    @Test fun `tres comensales sin internet pagan cada uno lo suyo y entre los tres suman la cuenta`() = runTest {
        val pantalla = mesa4EnPantalla()
        val pagado = mutableListOf<Int?>()
        for (producto in listOf("i3", "i2")) {
            separada(pantalla, producto)
            verLaNueva(pantalla)
            pagado += cobrar(pantalla)
            ver(pantalla, "o1")
        }
        pagado += cobrar(pantalla)
        assertEquals(listOf(8910, 3960, 11880), pagado)
        assertEquals(24750, pagado.sumOf { it!! })
        assertEquals(listOf("SPLIT_ORDER", "PAY_CASH", "SPLIT_ORDER", "PAY_CASH", "PAY_CASH").map { "$it PENDING" }, tablet.enLaCola())
    }

    @Test fun `la separación guarda en la cola lo que se llevó la nueva y lo que quedó en la original`() = runTest {
        val pantalla = mesa4EnPantalla()
        val k = separada(pantalla, "i3")
        assertEquals(json("""{"orderId":"o1","itemRefs":[{"id":"i3"}],"newLocalOrderId":"$k","importeCents":8910,"restoCents":15840,"sinAjustes":false}"""),
            tablet.payload("SPLIT_ORDER"))
        dice(pantalla, "Pagar $158.40")
        val k2 = separada(pantalla, "i2")
        assertEquals(json("""{"orderId":"o1","itemRefs":[{"id":"i2"}],"newLocalOrderId":"$k2","importeCents":3960,"restoCents":11880,"sinAjustes":false}"""),
            tablet.payload("SPLIT_ORDER"))
        dice(pantalla, "Pagar $118.80")
    }

    @Test fun `la original cobrada por lo que le quedó dice Ya pagada, también al volver a abrir la app`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        assertEquals(11880, cobrar(pantalla))
        dice(pantalla, "Ya pagada")
        assertNull(cobrar(pantalla))
        assertEquals(yaPagada, pantalla.blockedNotice.value)

        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        tablet.abrirMesa4()
        val otraVez = tablet.pantalla()
        otraVez.loadCheck()
        dice(otraVez, "Ya pagada")
    }

    // H71: la original abre el cobro de la cuenta nueva («Pago exitoso» y la mesa se suelta), también para lo que falte tras un abono.
    @Test fun `la original se cobra en la misma pantalla que la nueva mientras su separación no sube`() = runTest {
        val pantalla = mesa4EnPantalla()
        fun abre() = tablet.sesion.current()!!.let { listOf(it.totalCents, it.cobroSinRed, it.cobroPorSeparacion) }
        separada(pantalla, "i3")
        abonar(pantalla, 5840)
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertEquals(listOf(10000, true, true), abre())
        pantalla.cerrarCobroDeMesa()
        esperarHasta("cerrar el cobro") { !pantalla.isLoadingCheck.value }

        tablet.cuentas["o1"] = mesa4(TACOS, REFRESCO, total = 158.4, version = 4).copy(paymentStatus = "PARTIAL", preBillBalance = PreBillBalance(15840, 5840, 10000))
        tablet.plano = planoConMesa4(OpenCheckSummary("o1", total = 158.4, saldo = SaldoDeLaCuenta(158.4, 58.4, 100.0)), OpenCheckSummary("o2", total = 89.1))
        sube(pantalla, "SPLIT_ORDER ACKED", "PAY_CASH ACKED") { tipo, payload -> if (tipo == "SPLIT_ORDER") separacionSubida(payload) else SyncAck("", "ACKED") }
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertEquals("ya subió: la pantalla de siempre", listOf(10000, false, false), abre())
    }

    /** Lo que conecta `TableOrderScreen`: «Pagar», todo en efectivo, «Pago exitoso» y la mesa se suelta. */
    private fun TestScope.pagarYSoltar(pantalla: TableOrderViewModel, plano: TablesViewModel, cents: Int) {
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        val cuenta = CartItem(type = CartItemType.CustomAmount, name = "Cuenta Mesa 4", unitPrice = tablet.sesion.current()!!.totalCents)
        val cobro = tablet.cobro()
        cobro.setSplitConfig("FULLPAYMENT")
        cobro.startPaymentFlow(CartState(items = listOf(cuenta)), apertura = "cobro de $cents", habilitarPagoMixtoDeMesa = true, prepararMediosDeMesa = true, mesa = cobro.mesaPorCobrar())
        esperarHasta("elegir cómo paga") { cobro.state.value == PaymentFlowState.SelectingPaymentMethod(cents) }
        cobro.confirmCashPreset(cents)
        esperarHasta("«Pago exitoso»") { cobro.state.value is PaymentFlowState.Success }
        val pago = cobro.consumeCompletion()!!
        assertTrue("suelta la mesa", pago.liquidaLaMesa())
        plano.finishTableAfterPayment(cobroEnCola = pago.parteEnCola != null)
        esperarHasta("soltar la mesa") { tablet.sesion.current() == null }
        pantalla.viewModelScope.cancel() // la app sale de la cuenta al plano
    }

    @Test fun `de «Pagar» a soltar la mesa, la original pagada sin internet deja a la que todavía debe`() = runTest {
        coEvery { tablet.api.clearTable(SUCURSAL, "m4") } answers { tablet.enLinea { SimpleSuccessResponse(true) } }
        coEvery { tablet.api.getTables(SUCURSAL) } answers {
            tablet.enLinea { TablesResponse(data = tablet.plano, capabilities = TablesCapabilities(openTableNewVisit = true)) }
        }
        val pantalla = mesa4EnPantalla()
        val k = separada(pantalla, "i3")
        val plano = tablet.planoDeMesas()
        fun mesa() = tablet.repo.tables.value.single { it.id == "m4" }
        pagarYSoltar(pantalla, plano, 15840)
        assertEquals(listOf(k), cuentas().map { it.id })
        assertTrue("la otra todavía debe", mesa().isOccupied)

        plano.startOrderingCheck(mesa(), cuentas().single()) {}
        val otra = tablet.pantalla()
        otra.loadCheck()
        dice(otra, "Pagar $89.10")
        pagarYSoltar(otra, plano, 8910)
        assertTrue("ya nadie debe", mesa().isAvailable)
        assertEquals(listOf("SPLIT_ORDER", "PAY_CASH", "CLEAR_TABLE", "PAY_CASH", "CLEAR_TABLE").map { "$it PENDING" }, tablet.enLaCola())
        val cobros = tablet.disco.filas.filter { it.type == "PAY_CASH" }
        assertEquals(listOf("15840", "8910"), cobros.map { json(it.payloadJson).getValue("amountCents").jsonPrimitive.content })
    }

    @Test fun `una mesa abierta sin internet se separa y cada cuenta se cobra por lo suyo`() = runTest {
        abrirSinRed()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        val ronda = mandarRonda(pantalla, "Café" to 3500, "Cerveza" to 10000)
        separada(pantalla, "sync:$ronda:1")
        dice(pantalla, "Pagar $35.00")
        mandarRonda(pantalla, "Pan" to 2000) // lo que se pide después de separar
        dice(pantalla, "Pagar $55.00")
        assertEquals(5500, cobrar(pantalla))
        verLaNueva(pantalla)
        dice(pantalla, "Pagar $100.00")
        assertEquals(10000, cobrar(pantalla))
        dice(pantalla, "Ya pagada")
    }

    /** A12: con esto la CAJERA ya la puede cobrar con tarjeta: la terminal sólo cobra una cuenta que el SERVIDOR conoce. */
    @Test fun `la mesa abierta sin internet que sube con el cobro abierto se vuelve a cobrar con el id del SERVIDOR`() = runTest {
        abrirSinRed()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        val ronda = mandarRonda(pantalla, "Café" to 3500)
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertEquals("local-1" to true, tablet.sesion.current()!!.let { it.orderId to it.isProvisional })

        tablet.cuentas["o9"] = mesa4(REFRESCO.copy(productName = "Café", externalId = "sync:$ronda:0"), total = 35.0).copy(id = "o9", orderNumber = "1009")
        tablet.plano = planoConMesa4(OpenCheckSummary("o9", "1009", total = 35.0, itemCount = 1, version = 3))
        val planos = tablet.planos.get()
        tablet.sincronizar { _, _ -> SyncAck("", "ACKED", result = json("""{"localOrderId":"local-1","orderId":"o9","orderNumber":"1009","version":3}""")) }
        esperarHasta("subir la mesa y su ronda") { tablet.enLaCola().all { it.endsWith("ACKED") } && tablet.planoAlDia(planos + 2) }
        pantalla.cerrarCobroDeMesa()
        esperarHasta("leer la cuenta del SERVIDOR") { pantalla.check.value?.id == "o9" && !pantalla.isLoadingCheck.value }

        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        val cobro = tablet.sesion.current()!!
        assertEquals(TableSession.Mode.PAYING to "o9", cobro.mode to cobro.orderId)
        assertFalse("ya no es de este aparato", cobro.isProvisional || cobro.cobroSinRed)
        assertEquals(3500, cobro.totalCents)
    }

    // MARK: - Lo que dicen de cada una el plano y «Cuentas de la mesa»

    private fun importes() = cuentas().map(::textoCuentaEnPlano)

    @Test fun `sin internet la lista dice cuánto es de cada cuenta, también al volver a abrir la app`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        separada(pantalla, "i2") // de la nueva sale otra
        assertEquals(listOf("$118.80", "$89.10", "$39.60"), importes())
        assertEquals("Cobrar cuenta • $39.60", textoCobrarCuenta(cuentas().last(), null))
        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        assertEquals(listOf("$118.80", "$89.10", "$39.60"), importes())
    }

    /** El MESERO cobra una parte sin internet: queda en la cola y la mesa lo anota, como hace la pantalla con cada cobro. */
    private suspend fun TestScope.abonar(pantalla: TableOrderViewModel, cents: Int) {
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        val mesa = tablet.sesion.current()!!
        val fila = tablet.encolar("PAY_CASH", """{"${if (mesa.isProvisional) "localOrderId" else "orderId"}":"${mesa.orderId}","amountCents":$cents,"tipCents":0,"method":"CASH"}""")
        pantalla.registrarAbonoLegacy(PaymentCompletion("CUSTOMAMOUNT", mesa.totalCents - cents, orderId = mesa.orderId, colaDelCobro = ColaDelCobro.Outbox(fila)))
        pantalla.cerrarCobroDeMesa()
        esperarHasta("cerrar el cobro") { !pantalla.isLoadingCheck.value }
    }

    @Test fun `tras un abono sin internet la separada dice lo que le falta, también al volver a abrir la app`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        fun dicen(falta: String, conAbono: Boolean = true) {
            dicenLasTarjetas("$118.80", if (conAbono) "Por pagar $falta" else falta)
            assertEquals("Cobrar cuenta • $falta", textoCobrarCuenta(cuentas().last(), null))
        }
        dicen("$128.70", conAbono = false)
        abonar(pantalla, 6435)
        dice(pantalla, "Pagar $64.35")
        dicen("$64.35")
        abonar(pantalla, 2435) // un segundo abono parte de lo que falta: no se resta dos veces
        dice(pantalla, "Pagar $40.00")
        dicen("$40.00")
        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        dicen("$40.00")
    }

    @Test fun `con un abono y otra ronda después, la separada vuelve a quedar por sincronizar`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        val k = verLaNueva(pantalla)
        abonar(pantalla, 6435)
        dicenLasTarjetas("$118.80", "Por pagar $64.35")
        tablet.repo.importePorSincronizar(SUCURSAL, k) // lo que hace mandarle otra ronda
        dicenLasTarjetas("$118.80", "Por sincronizar")
    }

    private fun TestScope.dicenLasTarjetas(vararg textos: String) {
        runCatching { esperarHasta("leer ${textos.toList()}") { importes() == textos.toList() } }
        assertEquals(textos.toList(), importes())
    }

    // H45: la original es una cuenta del SERVIDOR: con un abono, su tarjeta dice lo mismo que dirá cuando suba.
    @Test fun `tras un abono sin internet la original también dice lo que le falta, y al subir no se le resta otra vez`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        dicenLasTarjetas("$118.80", "$128.70")
        abonar(pantalla, 5940)
        dice(pantalla, "Pagar $59.40")
        dicenLasTarjetas("Por pagar $59.40", "$128.70")
        abonar(pantalla, 1940) // un segundo abono parte de lo que falta
        dicenLasTarjetas("Por pagar $40.00", "$128.70")

        seReleeElPlano("o1" to 247.5) // vuelve la red y la cola todavía no sube
        dicenLasTarjetas("Por pagar $40.00", "$128.70")

        tablet.plano = planoConMesa4(OpenCheckSummary("o1", total = 118.8, saldo = SaldoDeLaCuenta(118.8, 78.8, 40.0)), OpenCheckSummary("o2", total = 128.7))
        sube(pantalla, "SPLIT_ORDER ACKED", "PAY_CASH ACKED", "PAY_CASH ACKED") { tipo, payload ->
            if (tipo == "SPLIT_ORDER") separacionSubida(payload) else SyncAck("", "ACKED")
        }
        dicenLasTarjetas("Por pagar $40.00", "$128.70")
    }

    @Test fun `la original con su abono sin subir dice lo que le falta al volver a abrir la app`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        abonar(pantalla, 5940)
        dicenLasTarjetas("Por pagar $59.40", "$128.70")
        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        assertEquals(listOf("Por pagar $59.40", "$128.70"), importes())
    }

    @Test fun `un abono con internet no toca la tarjeta, manda el saldo del SERVIDOR`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertFalse(tablet.sesion.current()!!.cobroSinRed)
        pantalla.registrarAbonoLegacy(PaymentCompletion("CUSTOMAMOUNT", 12375, orderId = "o1"))
        pantalla.cerrarCobroDeMesa()
        esperarHasta("cerrar el cobro") { !pantalla.isLoadingCheck.value }
        assertEquals(listOf("$247.50"), importes())
        tablet.plano = planoConMesa4(OpenCheckSummary("o1", total = 247.5, saldo = SaldoDeLaCuenta(247.5, 123.75, 123.75)))
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        assertEquals(listOf("Por pagar $123.75"), importes())
    }

    @Test fun `el abono no le inventa un importe a la separada que ya estaba por sincronizar`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = sinAjustes())
        separada(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        mandarRonda(pantalla, "Café" to 3500)
        dice(pantalla, "Pagar $165.00")
        abonar(pantalla, 6500)
        assertEquals("Por sincronizar", importes().last())
    }

    /** En cuanto [cambia] lo que debe la separada, su tarjeta ya no dice un importe que no es; tampoco al volver a abrir la app. */
    private fun yaNoDiceSuImporte(cambia: suspend TestScope.(TableOrderViewModel, String) -> Unit) = runTest {
        val pantalla = mesa4EnPantalla()
        val k = separada(pantalla, "i3")
        assertEquals(listOf("$158.40", "$89.10"), importes())
        cambia(pantalla, k)
        assertEquals("Por sincronizar", importes().last())
        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        assertEquals("Por sincronizar", importes().last())
    }
    @Test fun `con una ronda más, la separada ya no dice un importe`() = yaNoDiceSuImporte { pantalla, _ -> verLaNueva(pantalla); mandarRonda(pantalla, "Café" to 3000) }
    @Test fun `con un descuento tampoco`() = yaNoDiceSuImporte { _, k -> tablet.repo.applyOrderDiscount(SUCURSAL, k, "d1").getOrThrow() }
    @Test fun `ni si se le fusiona otra`() = yaNoDiceSuImporte { _, k -> tablet.repo.mergeOrders(SUCURSAL, k, "o1").getOrThrow() }

    @Test fun `la mesa abierta sin internet sigue sin importe, y lo que salió de ella sí lo dice`() = runTest {
        abrirSinRed()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        val ronda = mandarRonda(pantalla, "Café" to 3500, "Cerveza" to 10000)
        separada(pantalla, "sync:$ronda:1")
        assertEquals(listOf("Por sincronizar", "$100.00"), importes())
    }

    @Test fun `sin el importe del SERVIDOR la separada sigue por sincronizar`() = runTest {
        separada(mesa4EnPantalla(cuenta = sinPartes()), "i3")
        assertEquals("Por sincronizar", importes().last())
    }

    // MARK: - El plano se vuelve a leer antes de que la separación suba (A12)

    /** Vuelve la red y el SERVIDOR contesta el plano con [cuentas] (id → total) sin que la cola haya terminado. */
    private suspend fun seReleeElPlano(vararg cuentas: Pair<String, Double>) {
        tablet.conRed.value = true
        tablet.plano = conSusProductos(*cuentas.map { (id, total) -> OpenCheckSummary(id, total = total, itemCount = 3, version = 3) }.toTypedArray())
        tablet.repo.refresh(SUCURSAL).getOrThrow()
    }

    /** El plano como lo manda el SERVIDOR: la cuenta de la mesa, además, con sus productos. */
    private fun conSusProductos(vararg cuentas: OpenCheckSummary) = planoConMesa4(*cuentas).map { mesa -> mesa.copy(currentOrder = TableOrder("o1", "1001",
        total = cuentas.first().total, itemCount = 3, items = listOf(TACOS, REFRESCO, POZOLE).map { TableOrderItem(it.id, it.productName.orEmpty()) })) }

    @Test fun `mientras su separación espera en la cola, la original no vuelve a contar lo que ya se fue`() = runTest {
        tablet.plano = conSusProductos(OpenCheckSummary("o1", "1001", total = 247.5, itemCount = 3, version = 3))
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i3")
        repeat(2) { // el sondeo la vuelve a leer mientras espera
            seReleeElPlano("o1" to 247.5)
            assertEquals(listOf("$158.40", "$89.10"), importes())
            assertEquals(2, cuentas().first().itemCount)
            val enLaHoja = tablet.repo.tables.value.single().currentOrder!!
            assertEquals(Triple(158.4, 2, listOf("i1", "i2")), Triple(enLaHoja.total, enLaHoja.itemCount, enLaHoja.items.map { it.id }))
        }
        // Ya arriba, manda el SERVIDOR: otra tablet le agregó algo a la original.
        tablet.plano = planoConMesa4(OpenCheckSummary("o1", total = 208.4), OpenCheckSummary("o2", total = 89.1))
        sube(pantalla, "SPLIT_ORDER ACKED") { _, payload -> separacionSubida(payload) }
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        assertEquals(listOf("$208.40", "$89.10"), importes())
    }

    @Test fun `de una separada que ya subió sale otra que no, y la primera tampoco cuenta doble`() = runTest {
        val pantalla = mesa4EnPantalla()
        val k = separada(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        separada(pantalla, "i2")
        assertEquals(listOf("$118.80", "$89.10", "$39.60"), importes())
        tablet.plano = planoConMesa4(OpenCheckSummary("o1", total = 118.8), OpenCheckSummary("o2", total = 128.7))
        sube(pantalla, "SPLIT_ORDER ACKED", "SPLIT_ORDER PENDING") { _, payload ->
            separacionSubida(payload).takeIf { payload["newLocalOrderId"]?.jsonPrimitive?.content == k }
        }
        seReleeElPlano("o1" to 118.8, "o2" to 128.7)
        assertEquals(listOf("$118.80", "$89.10", "$39.60"), importes())
    }

    @Test fun `si el SERVIDOR rechaza la separación, la original vuelve a decir toda la cuenta`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i3")
        sube(pantalla, "SPLIT_ORDER REJECTED") { _, _ -> SyncAck("", "REJECTED", errorCode = "CONFLICT", message = "No se pudo separar") }
        seReleeElPlano("o1" to 247.5)
        assertEquals("$247.50", importes().first())
    }

    // MARK: - Lo que se pide después de separar

    @Test fun `sin descuentos, lo que la cuenta nueva pide después se suma a lo suyo`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = sinAjustes())
        separada(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        dice(pantalla, "Pagar $130.00")
        mandarRonda(pantalla, "Café" to 3500)
        dice(pantalla, "Pagar $165.00")
        assertEquals(16500, cobrar(pantalla))
    }

    /** El SERVIDOR le aplica a la cerveza el mismo 10 %: «Mesa 4 - 2» acaba en $227.70, no en $228.70. */
    @Test fun `con descuento, lo que se pide después deja la cuenta en gris y el botón nunca lo suma`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        val k = verLaNueva(pantalla)
        dice(pantalla, "Pagar $128.70")
        val k2 = separada(pantalla, "i2") // de la nueva sale otra, que hereda sus descuentos
        dice(pantalla, "Pagar $89.10")
        for ((cuenta, importe) in listOf(k to "$89.10", k2 to "$39.60", "o1" to "$118.80")) {
            ver(pantalla, cuenta)
            dice(pantalla, "Pagar $importe")
            mandarRonda(pantalla, "Cerveza" to 10000)
            enGris(pantalla, hayCambios)
        }
    }

    // MARK: - Sin un importe seguro no se ofrece ninguno

    @Test fun `sin el importe del SERVIDOR se separa igual y las cuentas esperan la conexión`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = sinPartes())
        val k = separada(pantalla, "i2", "i3")
        assertEquals(json("""{"orderId":"o1","itemRefs":[{"id":"i2"},{"id":"i3"}],"newLocalOrderId":"$k"}"""), tablet.payload("SPLIT_ORDER"))
        enGris(pantalla, faltaSuImporte)
        verLaNueva(pantalla)
        enGris(pantalla, faltaSuImporte)
        separada(pantalla, "i2") // la que sale de una sin importe tampoco lo tiene
        enGris(pantalla, faltaSuImporte)
        verLaNueva(pantalla)
        enGris(pantalla, faltaSuImporte)
    }

    /** Lo que la hoja «Separar en otra cuenta» sabe antes de que el MESERO toque el botón (H53). */
    private fun TestScope.seCobraria(pantalla: TableOrderViewModel): Boolean {
        var respuesta: Boolean? = null
        pantalla.viewModelScope.launch { respuesta = pantalla.loSeparadoSeCobraAqui() }
        esperarHasta("saber si lo separado se cobra aquí") { respuesta != null }
        return respuesta!!
    }

    @Test fun `si la cuenta no se pudo volver a leer, la hoja sabe que lo separado no se cobra todavía`() = runTest {
        val pantalla = mesa4EnPantalla()
        assertTrue(seCobraria(pantalla))
        pantalla.loadCheck() // tocó «Pagar», se fue la red y salió del cobro
        esperarHasta("volver a leer") { !pantalla.isLoadingCheck.value }
        assertFalse(seCobraria(pantalla))
        separada(pantalla, "i3")
        verLaNueva(pantalla)
        enGris(pantalla, faltaSuImporte)
    }

    @Test fun `sin el importe del SERVIDOR la hoja también lo sabe`() = runTest {
        assertFalse(seCobraria(mesa4EnPantalla(cuenta = sinPartes())))
    }

    @Test fun `lo que sale de una cuenta ya separada sin internet sí se cobra, y la hoja lo sabe`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        assertTrue(seCobraria(pantalla))
        separada(pantalla, "i3")
        verLaNueva(pantalla)
        assertEquals(8910, cobrar(pantalla))
    }

    /** El WiFi puede seguir conectado sin que el SERVIDOR conteste: la hoja mira lo mismo que la franja «Sin conexión». */
    @Test fun `la hoja de separar se entera de que no hay internet igual que la franja`() {
        assertTrue(laPantalla.contains("SepararEnOtraCuenta(viewModel, splittableItems, sinRed = !recompensasEnLinea)"))
        assertTrue(laPantalla.contains("value = !sinRed || viewModel.loSeparadoSeCobraAqui()"))
    }

    /** H51: al volver el internet, «falta confirmar su importe» seguía arriba de «Pagar $118.80». */
    @Test fun `cuando la separada sube y ya se sabe cuánto debe, se quita el aviso de que falta su importe`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = sinPartes())
        separada(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        enGris(pantalla, faltaSuImporte)
        tablet.cuentas["o2"] = mesa4(REFRESCO, POZOLE, total = 128.7, version = 1).copy(id = "o2", orderNumber = "1002")
        sube(pantalla, "SPLIT_ORDER ACKED") { _, payload -> separacionSubida(payload) }
        dice(pantalla, "Pagar $128.70")
        assertNull(pantalla.blockedNotice.value)
    }

    @Test fun `en la original el aviso espera a que su separación suba, aunque ya haya internet`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = sinPartes())
        separada(pantalla, "i2", "i3")
        enGris(pantalla, faltaSuImporte)
        tablet.conRed.value = true
        pantalla.loadCheck()
        esperarHasta("volver a leer") { !pantalla.isLoadingCheck.value }
        assertEquals(faltaSuImporte, pantalla.blockedNotice.value)
        tablet.cuentas["o1"] = mesa4(TACOS, total = 118.8, version = 4)
        sube(pantalla, "SPLIT_ORDER ACKED") { _, payload -> separacionSubida(payload) }
        dice(pantalla, "Pagar $118.80")
        assertNull(pantalla.blockedNotice.value)
    }

    @Test fun `al subir la separación no se borra un aviso que dice otra cosa`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = sinPartes())
        separada(pantalla, "i2", "i3")
        pantalla.showBlockedReason(ENVIA_ANTES_DE_MOVER)
        tablet.cuentas["o1"] = mesa4(TACOS, total = 118.8, version = 4)
        sube(pantalla, "SPLIT_ORDER ACKED") { _, payload -> separacionSubida(payload) }
        dice(pantalla, "Pagar $118.80")
        assertEquals(ENVIA_ANTES_DE_MOVER, pantalla.blockedNotice.value)
    }

    @Test fun `un cobro que entró a otra cola después de separar deja la original en gris`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        dice(pantalla, "Pagar $118.80")
        tablet.cobroEnOtraCola = true
        enGris(pantalla, hayCambios)
    }

    @Test fun `sin poder leer la cola no se cobra ninguna de las dos`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        dice(pantalla, "Pagar $118.80")
        tablet.disco.ilegible = true
        assertNull(cobrar(pantalla))
        dice(pantalla, "Pagar")
        verLaNueva(pantalla)
        assertNull(cobrar(pantalla))
        dice(pantalla, "Pagar")
    }

    @Test fun `sin una separación y sin el piloto todo sigue como hoy`() = runTest {
        val pantalla = mesa4EnPantalla()
        pantalla.loadCheck()
        dice(pantalla, "Pagar $247.50")
        assertNull(cobrar(pantalla))
        assertEquals(sinConfirmar, pantalla.blockedNotice.value)
    }

    // MARK: - Unas separaciones ya subieron y otras no

    @Test fun `con la primera ya arriba y la segunda en la cola, la original cobra sólo lo que le queda`() = runTest {
        val pantalla = mesa4EnPantalla()
        val pozole = separada(pantalla, "i3")
        separada(pantalla, "i2")
        tablet.cuentas.remove("o1") // la cuenta no se puede volver a leer
        sube(pantalla, "SPLIT_ORDER ACKED", "SPLIT_ORDER PENDING") { _, payload ->
            separacionSubida(payload).takeIf { payload["newLocalOrderId"]?.jsonPrimitive?.content == pozole }
        }
        assertEquals(listOf("Tacos"), pantalla.renglones())
        dice(pantalla, "Pagar $118.80")
        assertEquals(11880, cobrar(pantalla))
    }

    @Test fun `con todo arriba y la cuenta sin releer, la original espera su primera lectura`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i3")
        tablet.cuentas.remove("o1")
        sube(pantalla, "SPLIT_ORDER ACKED") { _, payload -> separacionSubida(payload) }
        enGris(pantalla, sinConfirmar)
        tablet.cuentas["o1"] = mesa4(TACOS, REFRESCO, total = 158.4, version = 4)
        pantalla.loadCheck()
        dice(pantalla, "Pagar $158.40")
    }

    @Test fun `cuando la separación ya subió, lo que debía mientras esperaba no regresa al botón`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i3")
        dice(pantalla, "Pagar $158.40")
        tablet.cuentas["o1"] = mesa4(TACOS, REFRESCO, POSTRE, total = 207.9, version = 5) // otro aparato le agregó un postre
        sube(pantalla, "SPLIT_ORDER ACKED") { _, payload -> separacionSubida(payload) }
        dice(pantalla, "Pagar $207.90")
        coEvery { tablet.api.getOrderDetail(SUCURSAL, "o1") } coAnswers { awaitCancellation() } // el SERVIDOR deja de contestar
        pantalla.loadCheck()
        runCurrent()
        assertEquals("Pagar", pantalla.boton())
    }

    @Test fun `si otro aparato agregó algo mientras la separación espera, no se cobra un importe incompleto`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i3")
        dice(pantalla, "Pagar $158.40")
        tablet.cuentas["o1"] = mesa4(TACOS, REFRESCO, POZOLE, POSTRE, total = 297.0, version = 4)
        tablet.conRed.value = true
        pantalla.loadCheck()
        esperarHasta("leer el postre") { pantalla.renglones() == listOf("Tacos", "Refresco", "Postre") && !pantalla.isLoadingCheck.value }
        enGris(pantalla, hayCambios)
    }

    /** Lo que #653 anota en la cola por cada separación directa ya está hecho y no trae importes. */
    @Test fun `una separación ya hecha en línea no cambia lo que debe nadie`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i3")
        tablet.cola.anotarHechoEnLinea(SUCURSAL, "SPLIT_ORDER", "o1")
        assertEquals(listOf("SPLIT_ORDER PENDING", "SPLIT_ORDER ACKED"), tablet.enLaCola())
        assertEquals(15840, cobrar(pantalla))
        verLaNueva(pantalla)
        assertEquals(8910, cobrar(pantalla))
    }

    // MARK: - Deshacer

    @Test fun `separar y deshacer deja la cuenta como estaba, y se puede volver a separar`() = runTest {
        val pantalla = mesa4EnPantalla()
        deshacer(pantalla, separada(pantalla, "i3"))
        dice(pantalla, "Pagar $247.50")
        separada(pantalla, "i2")
        dice(pantalla, "Pagar $207.90")
        assertEquals(20790, cobrar(pantalla))
        verLaNueva(pantalla)
        assertEquals(3960, cobrar(pantalla))
    }

    @Test fun `separar y deshacer sin internet, y la cuenta completa se cobra`() = runTest {
        val pantalla = mesa4EnPantalla()
        deshacer(pantalla, separada(pantalla, "i3"))
        assertEquals(24750, cobrar(pantalla))
    }

    @Test fun `deshacer la primera con la segunda en la cola no inventa un importe`() = runTest {
        val pantalla = mesa4EnPantalla()
        val pozole = separada(pantalla, "i3")
        separada(pantalla, "i2")
        deshacer(pantalla, pozole)
        enGris(pantalla, hayCambios)
    }

    @Test fun `con la separación ya arriba y su Deshacer en la cola, la original espera`() = runTest {
        val pantalla = mesa4EnPantalla()
        deshacer(pantalla, separada(pantalla, "i3"))
        tablet.cuentas.remove("o1")
        sube(pantalla, "SPLIT_ORDER ACKED", "MERGE_ORDERS PENDING") { tipo, payload -> separacionSubida(payload).takeIf { tipo == "SPLIT_ORDER" } }
        assertNull(cobrar(pantalla))
        assertEquals(hayCambios, pantalla.blockedNotice.value)
    }

    @Test fun `la cuenta que se está deshaciendo no se cobra`() = runTest {
        val pantalla = mesa4EnPantalla()
        deshacer(pantalla, separada(pantalla, "i3"))
        verLaNueva(pantalla)
        enGris(pantalla, hayCambios)
    }

    // MARK: - Rechazos

    /** Regresaron los productos, pero la cuenta nueva ya se cobró aquí: cobrar la original completa sería cobrarlos dos veces. */
    @Test fun `con la separación rechazada y el efectivo de la nueva en la cola, la original no se cobra ni recién leída`() = runTest {
        val pantalla = mesa4EnPantalla()
        val k = separada(pantalla, "i2", "i3")
        tablet.encolar("PAY_CASH", """{"localOrderId":"$k","amountCents":12870,"tipCents":0,"method":"CASH"}""")
        sube(pantalla, "SPLIT_ORDER REJECTED", "PAY_CASH PENDING") { tipo, _ ->
            SyncAck("", STATUS_REJECTED, errorCode = "ITEMS_NOT_RESOLVED", message = "No se pudo separar").takeIf { tipo == "SPLIT_ORDER" }
        }
        esperarHasta("leer la cuenta") { pantalla.chequeAlDia.value }
        assertEquals(listOf("Tacos", "Refresco", "Pozole"), pantalla.renglones())
        assertNull(cobrar(pantalla))
        assertEquals("Esta mesa tiene un cambio que el servidor rechazó: un gerente lo resuelve en Operaciones por revisar antes de cobrarla.",
            pantalla.blockedNotice.value)
    }

    /** La cuenta nueva (Refresco y Pozole) se cobró sin red y el SERVIDOR rechaza su separación; su efectivo sigue en la cola. Contesta su llave. */
    private suspend fun TestScope.rechazadaYCobrada(pantalla: TableOrderViewModel): String {
        val k = separada(pantalla, "i2", "i3")
        tablet.encolar("PAY_CASH", """{"localOrderId":"$k","amountCents":12870,"tipCents":0,"method":"CASH"}""", id = "cobro")
        sube(pantalla, "SPLIT_ORDER REJECTED", "PAY_CASH PENDING") { tipo, _ -> rechazo.takeIf { tipo == "SPLIT_ORDER" } }
        return k
    }
    private val rechazo = SyncAck("", STATUS_REJECTED, errorCode = "ITEMS_NOT_RESOLVED", message = "No se pudo separar")

    /** El GERENTE toca «Marcar resuelta» en la separación rechazada y regresa a la cuenta. Contesta lo que leyó. */
    private fun TestScope.marcarResuelta(pantalla: TableOrderViewModel): String {
        every { tablet.storage.userRole } returns "MANAGER"
        val bandeja = QuarantineViewModel(tablet.cola, tablet.storage, mockk(relaxed = true), mockk(relaxed = true), RoleManager(tablet.storage), mockk(relaxed = true))
        bandeja.load()
        esperarHasta("abrir Operaciones por revisar") { bandeja.items.value.isNotEmpty() }
        bandeja.dismiss(bandeja.items.value.single { it.type == "SPLIT_ORDER" }.id)
        esperarHasta("marcar") { bandeja.errorMessage.value != null || bandeja.successMessage.value != null }
        val lecturas = tablet.lecturas.get()
        pantalla.loadCheck()
        esperarHasta("regresar a la cuenta") { tablet.lecturas.get() > lecturas && !pantalla.isLoadingCheck.value }
        return (bandeja.errorMessage.value ?: bandeja.successMessage.value)!!
    }

    /** Sin esa fila nada liga el efectivo de la nueva con la original: se ofrecería cobrar otra vez los $247.50. */
    @Test fun `la separación rechazada no se marca resuelta con el efectivo de la nueva en la cola`() = runTest {
        val pantalla = mesa4EnPantalla()
        rechazadaYCobrada(pantalla)
        assertEquals("Falta subir lo que se cobró o agregó en esa cuenta. Márcala cuando termine.", marcarResuelta(pantalla))
        assertEquals(listOf("SPLIT_ORDER REJECTED", "PAY_CASH PENDING"), tablet.enLaCola())
        assertNull(cobrar(pantalla))
        assertEquals("Esta mesa tiene un cambio que el servidor rechazó: un gerente lo resuelve en Operaciones por revisar antes de cobrarla.",
            pantalla.blockedNotice.value)
    }

    @Test fun `ya subido ese efectivo, se marca y la original debe lo que dice el SERVIDOR`() = runTest {
        val pantalla = mesa4EnPantalla()
        rechazadaYCobrada(pantalla)
        tablet.cuentas["o1"] = mesa4().copy(paymentStatus = "PARTIAL", preBillBalance = PreBillBalance(24750, 12870, 11880))
        sube(pantalla, "SPLIT_ORDER REJECTED", "PAY_CASH ACKED") { _, _ -> SyncAck("", "ACKED", result = json("""{"orderId":"o1"}""")) }
        assertEquals("Operación marcada como resuelta", marcarResuelta(pantalla))
        assertEquals(listOf("PAY_CASH ACKED"), tablet.enLaCola())
        dice(pantalla, "Pagar \$118.80")
    }

    /** Un efectivo rechazado nunca se puede marcar: contarlo dejaría la original en gris para siempre. */
    @Test fun `con el efectivo de la nueva rechazado, se marca diciéndolo y la original se puede cobrar`() = runTest {
        val pantalla = mesa4EnPantalla()
        rechazadaYCobrada(pantalla)
        tablet.disco.resolve("cobro", STATUS_REJECTED, "BUSINESS_RULE", "La cuenta no existe", null)
        assertEquals("El cobro de esa cuenta no se registró: revísalo antes de cobrar la original.", marcarResuelta(pantalla))
        assertEquals(listOf("PAY_CASH REJECTED"), tablet.enLaCola())
        dice(pantalla, "Pagar \$247.50")
    }

    @Test fun `si de la nueva sólo falta liberar la mesa, se marca`() = runTest {
        val pantalla = mesa4EnPantalla()
        val k = separada(pantalla, "i3")
        tablet.encolar("CLEAR_TABLE", """{"tableId":"m4","localOrderId":"$k"}""")
        sube(pantalla, "SPLIT_ORDER REJECTED", "CLEAR_TABLE PENDING") { tipo, _ -> rechazo.takeIf { tipo == "SPLIT_ORDER" } }
        assertEquals("Operación marcada como resuelta", marcarResuelta(pantalla))
    }

    @Test fun `al volver al plano, una vez, dice cuál no se pudo separar y dónde quedó lo suyo`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i3")
        sube(pantalla, "SPLIT_ORDER REJECTED") { _, _ -> rechazo }
        assertEquals(listOf("o1"), cuentas().map { it.id })
        assertEquals("No se pudo separar «Mesa 4 - 2»" to
            "Lo que agregaste y cobraste se quedó en la cuenta original. Está en «Operaciones por revisar»: avísale a un gerente.",
            tablet.repo.tomarAvisoDeAperturasRechazadas(SUCURSAL))
        assertNull(tablet.repo.tomarAvisoDeAperturasRechazadas(SUCURSAL))
    }

    @Test fun `en Operaciones por revisar, cada separación dice cómo se llama en el POS`() {
        val bandeja = QuarantineViewModel(tablet.cola, tablet.storage, mockk(relaxed = true), mockk(relaxed = true), RoleManager(tablet.storage), mockk(relaxed = true))
        assertEquals(listOf("Separar cuenta", "Separar por puesto"), listOf("SPLIT_ORDER", "SPLIT_BY_SEAT").map(bandeja::describeType))
    }

    // MARK: - La cocina no mueve dinero

    @Test fun `liberar un tiempo antes y después de separar no cambia lo que debe cada quien`() = runTest {
        val pantalla = mesa4EnPantalla()
        tablet.encolar("KDS_ITEM_PROGRESS", """{"orderId":"o1","orderItemIds":["i1"]}""")
        separada(pantalla, "i3")
        val rechazada = tablet.encolar("KDS_TICKET_MARK", """{"orderId":"o1"}""")
        tablet.disco.resolve(rechazada, STATUS_REJECTED, "BUSINESS_RULE", "Ya se había entregado", null)
        separada(pantalla, "i2")
        tablet.encolar("KDS_ITEM_PROGRESS", """{"orderId":"o1","orderItemIds":["i2"]}""")
        val pagado = cuentas().map { cuenta -> ver(pantalla, cuenta.id); cobrar(pantalla) }
        assertEquals(listOf(11880, 8910, 3960), pagado)
    }

    @Test fun `con cocina por subir, cancelar la cuenta sigue saliendo detrás de ella`() = runTest {
        abrirMesa4()
        tablet.encolar("KDS_ITEM_PROGRESS", """{"orderId":"o1","orderItemIds":["i1"]}""")
        assertEquals(Aplicado.AL_SINCRONIZAR, tablet.repo.cancelOrder(SUCURSAL, "o1", "Error").getOrThrow())
        assertEquals(listOf("KDS_ITEM_PROGRESS PENDING", "CANCEL_ORDER PENDING"), tablet.enLaCola())
    }

    // MARK: - Con internet y la separación todavía en la cola

    /** [enElServidor]: la separación sí llegó o no; la respuesta se perdió de las dos maneras. */
    private fun conLaRespuestaPerdida(enElServidor: OrderDetail) = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        coEvery { tablet.api.splitOrder(SUCURSAL, "o1", any()) } answers { tablet.cuentas["o1"] = enElServidor; throw SocketTimeoutException() }
        separada(pantalla, "i3")
        esperarHasta("leer la cuenta al día") { pantalla.chequeAlDia.value && !pantalla.isLoadingCheck.value }
        assertEquals(listOf("Tacos", "Refresco"), pantalla.renglones())
        dice(pantalla, "Pagar $158.40")
        assertEquals(15840, cobrar(pantalla))
    }

    @Test fun `la cuenta leída antes de que suba su separación dice y cobra sólo lo que le queda`() = conLaRespuestaPerdida(mesa4(version = 4))

    @Test fun `si la separación sí llegó y se perdió la respuesta, el importe es el mismo`() =
        conLaRespuestaPerdida(mesa4(TACOS, REFRESCO, total = 158.4, version = 4).copy(discountAmount = 16.0, serviceChargeAmount = 14.4))

    // MARK: - La cuenta nueva leída con su folio antes de que se confirme su separación

    /**
     * Se separó el Pozole, el SERVIDOR lo hizo y se perdió la respuesta: el plano trae la cuenta nueva con su folio mientras su fila sigue
     * en la cola. La pantalla se queda en ella. [llave]: lo que el SERVIDOR dice de con qué llave nació, sabiendo la de verdad.
     */
    private suspend fun TestScope.leidaConSuFolio(llave: (String) -> String?, cobradaAqui: Boolean = false): Pair<TableOrderViewModel, String> {
        val pantalla = mesa4EnPantalla(sinRed = false)
        coEvery { tablet.api.splitOrder(SUCURSAL, "o1", any()) } answers {
            tablet.cuentas["o1"] = mesa4(TACOS, REFRESCO, total = 158.4, version = 4)
            throw SocketTimeoutException()
        }
        val k = separada(pantalla, "i3")
        if (cobradaAqui) tablet.encolar("PAY_CASH", """{"localOrderId":"$k","amountCents":8910,"tipCents":0,"method":"CASH"}""")
        tablet.cuentas["o2"] = mesa4(POZOLE, total = 89.1, version = 1).copy(id = "o2", orderNumber = "1002",
            separadaDe = CuentaDeOrigen("o1", "1001", llave(k)))
        tablet.plano = planoConMesa4(OpenCheckSummary("o1", "1001", total = 158.4, version = 4), OpenCheckSummary("o2", "1002", total = 89.1))
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        ver(pantalla, "o2")
        return pantalla to k
    }

    @Test fun `la cuenta nueva ya cobrada aquí no se cobra otra vez al leerla con su folio`() = runTest {
        val (pantalla, _) = leidaConSuFolio({ it }, cobradaAqui = true)
        assertFalse(abreElCobro(pantalla))
        assertEquals("Esperando que suba el pago anterior", pantalla.blockedNotice.value)
        tablet.conRed.value = false // la red regresó sólo un momento
        esperarHasta("terminar la relectura que pidió «Pagar»") { !pantalla.isLoadingCheck.value } // mientras dura dice «se está actualizando»
        assertFalse(abreElCobro(pantalla))
        assertEquals(hayCambios, pantalla.blockedNotice.value)
    }

    /** Cobrada por su folio, la misma cuenta seguiría en la mesa como «Por sincronizar» y se cobraría otra vez. */
    @Test fun `la cuenta nueva leída con su folio espera a que suba su separación`() = runTest {
        val (pantalla, _) = leidaConSuFolio({ it })
        assertFalse(abreElCobro(pantalla))
        assertEquals(hayCambios, pantalla.blockedNotice.value)
        tablet.conRed.value = false
        assertFalse(abreElCobro(pantalla))
        assertEquals(hayCambios, pantalla.blockedNotice.value)
    }

    @Test fun `al confirmarse la separación, su efectivo cuenta una sola vez`() = runTest {
        val (pantalla, _) = leidaConSuFolio({ it }, cobradaAqui = true)
        sube(pantalla, "SPLIT_ORDER ACKED", "PAY_CASH PENDING") { tipo, payload -> separacionSubida(payload).takeIf { tipo == "SPLIT_ORDER" } }
        assertFalse(abreElCobro(pantalla))
        assertEquals(8910, tablet.cola.trabajoSinResolverDeLaOrden(SUCURSAL, setOf("o2")).cobradoEnColaCents)
        tablet.sincronizar { _, _ -> SyncAck("", "ACKED", result = json("""{"orderId":"o2","remainingBalanceCents":0}""")) }
        esperarHasta("cerrar la cuenta ya cobrada") { tablet.sesion.current() == null }
        assertEquals(listOf("SPLIT_ORDER ACKED", "PAY_CASH ACKED"), tablet.enLaCola())
        assertEquals(0, tablet.cola.trabajoSinResolverDeLaOrden(SUCURSAL, setOf("o2")).cobradoEnColaCents)
        assertFalse(abreElCobro(pantalla))
    }

    // MARK: - Cancelar la cuenta nueva con su efectivo en la cola

    /** «Cancelar cuenta» de la que está a la vista; contesta lo que leyó el MESERO. */
    private fun TestScope.cancelarCuenta(pantalla: TableOrderViewModel): Pair<Boolean, String> {
        var dijo: Pair<Boolean, String>? = null
        pantalla.anularCuenta("Error") { ok, texto -> dijo = ok to texto }
        esperarHasta("cancelar la cuenta") { dijo != null }
        return dijo!!
    }

    /** Directa, el SERVIDOR la cancelaba y el efectivo llegaba después a una cuenta que ya no existe. */
    @Test fun `la cuenta nueva leída con su folio no se cancela con su efectivo por subir, guardado con la llave de aquí`() = runTest {
        val (pantalla, _) = leidaConSuFolio({ it }, cobradaAqui = true)
        assertEquals(false to yaTienePagos, cancelarCuenta(pantalla))
        assertEquals(listOf("SPLIT_ORDER PENDING", "PAY_CASH PENDING"), tablet.enLaCola())
    }

    @Test fun `si aun así se pide, sale detrás de su efectivo, también tras reiniciar la app`() = runTest {
        leidaConSuFolio({ it }, cobradaAqui = true)
        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        assertEquals(Aplicado.AL_SINCRONIZAR, tablet.repo.cancelOrder(SUCURSAL, "o2", "Error").getOrThrow())
        assertEquals(listOf("SPLIT_ORDER PENDING", "PAY_CASH PENDING", "CANCEL_ORDER PENDING"), tablet.enLaCola())
        assertEquals("o2", tablet.payload("CANCEL_ORDER").getValue("orderId").jsonPrimitive.content)
    }

    /** Ese dinero ya está en la caja y su fila se queda horas esperando a un gerente: la cuenta no se cancela por debajo. */
    @Test fun `con su efectivo rechazado, la cuenta nueva no se cancela y dice lo mismo que Pagar`() = runTest {
        val (pantalla, _) = leidaConSuFolio({ it }, cobradaAqui = true)
        sube(pantalla, "SPLIT_ORDER ACKED", "PAY_CASH PENDING") { tipo, payload -> separacionSubida(payload).takeIf { tipo == "SPLIT_ORDER" } }
        tablet.disco.resolve(tablet.disco.filas.last { it.type == "PAY_CASH" }.id, STATUS_REJECTED, "BUSINESS_RULE", "No se pudo registrar", null)
        assertFalse(abreElCobro(pantalla))
        assertEquals(MESA_COBRO_POR_REVISAR, pantalla.blockedNotice.value)
        assertEquals(false to MESA_COBRO_POR_REVISAR, cancelarCuenta(pantalla))
        assertEquals(listOf("SPLIT_ORDER ACKED", "PAY_CASH REJECTED"), tablet.enLaCola())
    }

    // H58: con la otra cuenta abierta, la mesa sigue ocupada.
    @Test fun `al cancelar una de las dos cuentas no se anuncia la mesa liberada, y con la última sí`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        val quedan = mutableListOf(OpenCheckSummary("o1", "1001", total = 158.4), OpenCheckSummary("o2", "1002", total = 89.1))
        tablet.cuentas["o2"] = mesa4(POZOLE, total = 89.1, version = 1).copy(id = "o2", orderNumber = "1002")
        tablet.plano = planoConMesa4(*quedan.toTypedArray())
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        coEvery { tablet.api.cancelOrder(SUCURSAL, any(), any()) } answers {
            quedan.removeAll { it.id == secondArg<String>() }
            tablet.plano = planoConMesa4(*quedan.toTypedArray())
            SimpleSuccessResponse()
        }
        ver(pantalla, "o2")
        assertEquals(true to "Cuenta cancelada — Mesa 4 - 2", cancelarCuenta(pantalla))
        // Al cancelar, la pantalla se cierra: la otra cuenta se abre otra vez desde el plano.
        assertEquals(true to "Cuenta cancelada — Mesa 4 liberada", cancelarCuenta(mesa4EnPantalla(sinRed = false)))
    }

    // H57: el efectivo de la cuenta todavía no sube: el SERVIDOR rechazaría la cancelación, y alguien tendría que revisarla.
    private val yaTienePagos = "Esta cuenta ya tiene pagos registrados y ya no se puede cancelar. Si hay que devolver dinero, alguien con permiso lo hace con Reembolso en el POS o en el panel."

    /** Lo que dice «Cancelar cuenta» en gris; null = se puede tocar. */
    private fun TestScope.cancelarDice(pantalla: TableOrderViewModel, motivo: String?) {
        runCatching { esperarHasta("leer la cola") { pantalla.motivoParaNoCancelar == motivo && !pantalla.isLoadingCheck.value } }
        assertEquals(motivo, pantalla.motivoParaNoCancelar)
    }

    @Test fun `con la mitad en efectivo por subir, «Cancelar cuenta» sale en gris, también cuando la cuenta ya cambió de id`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        cancelarDice(pantalla, null)
        abonar(pantalla, 6435)
        cancelarDice(pantalla, yaTienePagos)
        tablet.cuentas["o2"] = mesa4(REFRESCO, POZOLE, total = 128.7, version = 1).copy(id = "o2", orderNumber = "1002")
        sube(pantalla, "SPLIT_ORDER ACKED", "PAY_CASH PENDING") { tipo, payload -> separacionSubida(payload).takeIf { tipo == "SPLIT_ORDER" } }
        assertEquals("o2", tablet.sesion.current()?.orderId)
        cancelarDice(pantalla, yaTienePagos)
        sube(pantalla, "SPLIT_ORDER ACKED", "PAY_CASH ACKED") { _, _ -> SyncAck("", "ACKED", result = json("""{"orderId":"o2","remainingBalanceCents":6435}""")) }
        cancelarDice(pantalla, null) // ya sin nada en la cola, decide el SERVIDOR
    }

    @Test fun `el efectivo de una cuenta no pone en gris «Cancelar cuenta» de la otra`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        abonar(pantalla, 6435)
        tablet.encolar("COMP_ORDER", """{"orderId":"o1"}""")
        ver(pantalla, "o1")
        esperarHasta("leer la cola de la original") { pantalla.motivoParaNoSeparar?.startsWith("Esta mesa tiene cambios sin sincronizar") == true }
        assertNull(pantalla.motivoParaNoCancelar)
    }

    @Test fun `leída con su folio antes de que suba, también sale en gris`() = runTest {
        val (pantalla, _) = leidaConSuFolio({ it }, cobradaAqui = true)
        cancelarDice(pantalla, yaTienePagos)
    }

    @Test fun `con el efectivo en la cola de cobros también`() = runTest {
        tablet.colaDeCobros = mockk<CashPaymentRepository>(relaxed = true).also {
            coEvery { it.efectivoDelPedido("o1") } returns EfectivoDelPedido.EN_COLA
            coEvery { it.cobrosDelPedido(any(), any()) } returns emptyList()
        }
        cancelarDice(mesa4EnPantalla(sinRed = false), yaTienePagos)
    }

    @Test fun `el efectivo que entró a la cola con el botón ya pintado también frena la cancelación`() = runTest {
        val pantalla = mesa4EnPantalla()
        cancelarDice(pantalla, null)
        tablet.encolar("PAY_CASH", """{"orderId":"o1","amountCents":12375,"tipCents":0,"method":"CASH"}""")
        assertNull("el botón sigue prendido", pantalla.motivoParaNoCancelar)
        assertEquals(false to yaTienePagos, cancelarCuenta(pantalla))
        assertEquals(listOf("PAY_CASH PENDING"), tablet.enLaCola())
        assertEquals("la cuenta sigue a la vista", "o1", tablet.sesion.current()?.orderId)
    }

    /** hz:14c40593:D14: con algo separado sin subir, el cobro que espera en la cola de cobros se dice antes que el importe por confirmar. */
    @Test fun `separada sin internet y con un efectivo en la cola de cobros, «Pagar» dice que espera ese pago`() = runTest {
        var efectivo = EfectivoDelPedido.NINGUNO
        tablet.colaDeCobros = mockk<CashPaymentRepository>(relaxed = true).also {
            coEvery { it.efectivoDelPedido(any()) } answers { if (firstArg<String>() == "o1") efectivo else EfectivoDelPedido.NINGUNO }
            coEvery { it.cobrosDelPedido(any(), any()) } returns emptyList()
        }
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        efectivo = EfectivoDelPedido.EN_COLA
        tablet.cobroEnOtraCola = true
        assertFalse(abreElCobro(pantalla))
        assertEquals("Esperando que suba el pago anterior", pantalla.blockedNotice.value)
    }

    // H59: el mismo motivo desde la hoja de la mesa y en «Cancelar» varias, también con la app recién abierta.
    @Test fun `desde el plano no se cancela la que tiene efectivo por subir, y las demás sí`() = runTest {
        leidaConSuFolio({ it }, cobradaAqui = true)
        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        val plano = tablet.planoDeMesas()
        try {
            fun hoja(id: String) = tablet.repo.tables.value.single().let { m -> m.soloLaCuenta(m.openOrders.single { it.id == id }) }
            plano.selectTable("m4") // su hoja, abierta
            plano.anularCuenta(hoja("o2"), "Error")
            esperarHasta("contestar en la hoja") { plano.actionState.value.let { it != TableActionState.Idle && it != TableActionState.Working } }
            assertEquals(TableActionState.Error(yaTienePagos), plano.actionState.value)
            var enCola = 0
            var lote: Triple<Int, Int, String?>? = null
            plano.bulkAnular(listOf(hoja("o2"), hoja("o1")), "Error", alEncolar = { enCola = it }) { ok, fail, motivo -> lote = Triple(ok, fail, motivo) }
            esperarHasta("terminar con las dos") { lote != null }
            assertEquals(Triple(0, 1, "Mesa 4 - 2: $yaTienePagos"), lote)
            assertEquals("la otra espera a que suba su separación", 1, enCola)
        } finally { plano.viewModelScope.cancel() }
        assertEquals(listOf("SPLIT_ORDER PENDING", "PAY_CASH PENDING", "CANCEL_ORDER PENDING"), tablet.enLaCola())
        assertEquals("o1", tablet.payload("CANCEL_ORDER").getValue("orderId").jsonPrimitive.content)
    }

    @Test fun `sólo el efectivo que va a subir lo pone en gris`() {
        fun conFila(tipo: String, estado: String) = motivoParaNoCancelar(EnLasColas(listOf(FilaDeLaOrden("f", tipo, estado, 6435))))
        assertEquals(yaTienePagos, conFila("PAY_CASH", STATUS_PENDING))
        assertNull(conFila("ADD_ITEMS", STATUS_PENDING))
        assertNull("el rechazado lo dice el toque", conFila("PAY_CASH", STATUS_REJECTED))
        assertNull("sin poder leer la cola, como siempre", motivoParaNoCancelar(null))
    }

    @Test fun `en la tableta y en el teléfono, el botón recibe ese motivo`() =
        assertEquals(2, laPantalla.split("motivoParaNoCancelar = viewModel.motivoParaNoCancelar").size - 1)

    // H73: la que RECIBE tiene efectivo por subir. Se juntaba: «Ya pagada» volvía a «Pagar» y la unión subía para que el SERVIDOR la rechazara.
    private val esperaElPago = "Esperando que suba el pago anterior"
    /** La «Mesa 4» y, en la 5, la cuenta «o9» que se le quiere juntar. */
    private fun conOtraMesa() {
        tablet.plano = planoConMesa4() + DiningTable("m5", "5", status = "OCCUPIED", openOrders = listOf(OpenCheckSummary("o9", "1009", total = 50.0)))
    }
    private fun TestScope.juntarLaDeLaMesa5(pantalla: TableOrderViewModel): Pair<Boolean, String> {
        var dijo: Pair<Boolean, String>? = null
        pantalla.mergeFrom("o9", "m5") { ok, msg -> dijo = ok to msg }
        esperarHasta("contestar al juntar") { dijo != null && !pantalla.isLoadingCheck.value }
        return dijo!!
    }
    private fun TestScope.fusionarSaleEnGris(pantalla: TableOrderViewModel) {
        pantalla.loadCheck()
        runCatching { esperarHasta("pintarse en gris") { pantalla.motivoParaNoFusionar == esperaElPago && !pantalla.isLoadingCheck.value } }
        assertEquals(esperaElPago, pantalla.motivoParaNoFusionar)
    }

    @Test fun `a la cuenta ya pagada sin internet no se le junta otra y sigue «Ya pagada»`() = runTest {
        conOtraMesa()
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2")
        assertNull(pantalla.motivoParaNoFusionar)
        assertEquals(20790, cobrar(pantalla))
        dice(pantalla, "Ya pagada")
        val antes = tablet.enLaCola()
        assertEquals(false to esperaElPago, juntarLaDeLaMesa5(pantalla))
        assertEquals("ninguna unión en la cola", antes, tablet.enLaCola())
        dice(pantalla, "Ya pagada")
        fusionarSaleEnGris(pantalla)
    }

    @Test fun `con el efectivo de ésta en la cola de cobros tampoco se le junta otra`() = runTest {
        tablet.colaDeCobros = mockk<CashPaymentRepository>(relaxed = true).also {
            coEvery { it.efectivoDelPedido(any()) } answers { if (firstArg<String>() == "o1") EfectivoDelPedido.EN_COLA else EfectivoDelPedido.NINGUNO }
            coEvery { it.cobrosDelPedido(any(), any()) } returns emptyList()
        }
        conOtraMesa()
        val pantalla = mesa4EnPantalla(sinRed = false)
        assertEquals(false to esperaElPago, juntarLaDeLaMesa5(pantalla))
        coVerify(exactly = 0) { tablet.api.mergeOrders(any(), any(), any()) }
        fusionarSaleEnGris(pantalla)
    }

    @Test fun `el efectivo de la que se junta en la cola de mesas no cambia nada, sale detrás de él`() = runTest {
        conOtraMesa()
        val pantalla = mesa4EnPantalla()
        tablet.encolar("PAY_CASH", """{"orderId":"o9","amountCents":5000,"tipCents":0,"method":"CASH"}""")
        assertEquals(true to "Se aplicará al sincronizar", juntarLaDeLaMesa5(pantalla))
        assertEquals(listOf("PAY_CASH PENDING", "MERGE_ORDERS PENDING"), tablet.enLaCola())
        assertNull(pantalla.motivoParaNoFusionar)
    }

    @Test fun `sólo el efectivo que va a subir frena juntar otra`() {
        fun conFila(tipo: String, estado: String) = motivoParaNoRecibirOtra(EnLasColas(listOf(FilaDeLaOrden("f", tipo, estado, 6435))))
        assertEquals(esperaElPago, conFila("PAY_CASH", STATUS_PENDING))
        assertNull(conFila("ADD_ITEMS", STATUS_PENDING))
        assertNull(conFila("PAY_CASH", STATUS_REJECTED))
        assertNull("sin poder leer la cola, como siempre", motivoParaNoRecibirOtra(null))
    }

    @Test fun `en la tableta y en el teléfono, «Fusionar cuentas» recibe su motivo`() =
        assertEquals(2, laPantalla.split("motivoParaNoFusionar = viewModel.motivoParaNoFusionar").size - 1)

    @Test fun `la cuenta que separó otra tablet se cobra como cualquiera`() = runTest {
        val (pantalla, _) = leidaConSuFolio({ "la-llave-de-otra-tablet" })
        assertTrue(abreElCobro(pantalla))
        assertEquals(8910, tablet.sesion.current()?.totalCents)
    }

    @Test fun `si el SERVIDOR no dice con qué llave nació, se cobra como hoy`() = runTest {
        val (pantalla, _) = leidaConSuFolio({ null })
        assertTrue(abreElCobro(pantalla))
        assertEquals(8910, tablet.sesion.current()?.totalCents)
    }

    /** Los $14.40 de servicio de esa cuenta ya van dentro de cada producto: «Cargo por servicio $22.50» era el de la mesa completa. */
    @Test fun `el ticket de la original no repite el cargo por servicio de la mesa completa`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        coEvery { tablet.api.splitOrder(SUCURSAL, "o1", any()) } throws SocketTimeoutException()
        separada(pantalla, "i3")
        dice(pantalla, "Pagar $158.40")
        assertEquals(listOf(true, 15840, 0), listOf(abreElCobro(pantalla), tablet.sesion.current()?.totalCents, tablet.sesion.current()?.serviceChargeCents))
    }

    @Test fun `Repetir y Marchar en la original no traen lo que ya se fue`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        val pedidos = slot<List<ComandaDispatcher.Pedido>>()
        every { tablet.cocina.despacharEnFondo(any(), any(), capture(pedidos), any(), any(), any(), any(), any()) } returns mockk(relaxed = true)
        pantalla.marcharCourse(null)
        esperarHasta("mandar la hoja") { pedidos.isCaptured } // lee el tipo de la cuenta antes de salir
        assertEquals(listOf("Tacos"), pedidos.captured.flatMap { it.lines }.map { it.productName })
        pantalla.repeatCourse(null)
        assertEquals(listOf("Tacos"), pantalla.pending.value.map { it.item.name })
    }

    // MARK: - Tocar en cuanto se ve la cuenta

    /**
     * Abre la cuenta nueva y da [toque] mientras la tablet todavía lee cuánto debe; esa lectura termina primero. [antesDeSuSaldo]: las
     * lecturas que el toque hace antes de la del saldo; no esperan, o las dos del saldo nunca se cruzarían.
     */
    private fun TestScope.alAbrirLaNueva(pantalla: TableOrderViewModel, antesDeSuSaldo: Int = 0, toque: () -> Unit) {
        val (alAbrir, alTocar) = List(2) { CompletableDeferred<Unit>() }
        repeat(2) { tablet.puertas += alAbrir } // abrir la cuenta hace dos lecturas a la vez y cualquiera llega primero: cuánto debe y qué frena separarla
        repeat(antesDeSuSaldo) { tablet.puertas += CompletableDeferred(Unit) }
        repeat(20) { tablet.puertas += alTocar }
        verLaNueva(pantalla)
        esperarHasta("empezar a leer cuánto debe") { tablet.puertas.size <= 20 + antesDeSuSaldo }
        toque()
        esperarHasta("leer lo de antes del saldo") { tablet.puertas.size <= 20 }
        repeat(50) { runCurrent(); Thread.sleep(2) } // el toque llega a pedir su saldo: espera su turno, no hay nada que mirar
        alAbrir.complete(Unit)
        esperarHasta("saber cuánto debe") { pantalla.saldoDeMesaConocido }
        alTocar.complete(Unit)
    }

    @Test fun `Pagar en cuanto se ve la cuenta nueva la cobra, sin pedir que se intente otra vez`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i3")
        var abrio: Boolean? = null
        alAbrirLaNueva(pantalla) { pantalla.viewModelScope.launch { abrio = pantalla.preparePagar() } }
        esperarHasta("tocar Pagar") { abrio != null }
        assertNull(pantalla.blockedNotice.value)
        assertEquals(8910, tablet.sesion.current()!!.takeIf { abrio == true }?.totalCents)
    }

    @Test fun `separar en cuanto se ve la cuenta nueva no pierde los importes`() = runTest {
        val pantalla = mesa4EnPantalla()
        val k = separada(pantalla, "i2", "i3")
        var hecha = false
        alAbrirLaNueva(pantalla, antesDeSuSaldo = 1) { pantalla.viewModelScope.launch { pantalla.separar(listOf("i3")); hecha = true } }
        esperarHasta("separar") { hecha }
        assertEquals(json("""{"localOrderId":"$k","itemRefs":[{"id":"i3"}],"newLocalOrderId":"${nueva()}","importeCents":8910,"restoCents":3960,"sinAjustes":false}"""),
            tablet.payload("SPLIT_ORDER"))
    }

    // MARK: - «Por sincronizar»

    @Test fun `las dos cuentas dicen Por sincronizar hasta que su separación sube`() = runTest {
        val pantalla = mesa4EnPantalla()
        assertFalse(pantalla.separacionPorSincronizar)
        val k = separada(pantalla, "i2", "i3")
        dice(pantalla, "Pagar $118.80")
        assertTrue(pantalla.separacionPorSincronizar)
        ver(pantalla, k)
        assertTrue(pantalla.separacionPorSincronizar)

        tablet.cuentas["o1"] = mesa4(TACOS, total = 118.8, version = 4)
        tablet.cuentas["o2"] = mesa4(REFRESCO, POZOLE, total = 128.7, version = 1).copy(id = "o2", orderNumber = "1002")
        sube(pantalla, "SPLIT_ORDER ACKED") { _, payload -> separacionSubida(payload) }
        esperarHasta("leer la cuenta nueva del SERVIDOR") { pantalla.check.value?.id == "o2" && pantalla.chequeAlDia.value }
        assertFalse(pantalla.separacionPorSincronizar)
        dice(pantalla, "Pagar $128.70")
        tablet.repo.refresh(SUCURSAL)
        pantalla.switchToCheck(cuentas().first { it.id == "o1" })
        esperarHasta("leer la original") { pantalla.check.value?.id == "o1" && pantalla.chequeAlDia.value }
        assertFalse(pantalla.separacionPorSincronizar)
        dice(pantalla, "Pagar $118.80")
    }

    /**
     * H51: la pantalla guarda la foto de la cuenta con su id LOCAL; cuando sube, el plano ya la trae con el del SERVIDOR y sólo la sesión
     * viva tiene los dos. `TableOrderScreen` no cabe en una prueba: se revisa con qué ids la busca.
     */
    @Test fun `al subir, la cuenta que se ve sólo se encuentra en el plano con los ids de la sesión viva`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        val foto = tablet.sesion.current()!!
        tablet.plano = planoConMesa4(OpenCheckSummary("o1", total = 118.8), OpenCheckSummary("o2", total = 128.7))
        sube(pantalla, "SPLIT_ORDER ACKED") { _, payload -> separacionSubida(payload) }
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        assertEquals(emptyList<String>(), cuentas().map { it.id }.filter { it in foto.idsDeLaOrden })
        assertEquals(listOf("o2"), cuentas().map { it.id }.filter { it in foto.idsDeLaOrden + tablet.sesion.current()!!.idsDeLaOrden })
    }

    private val laPantalla by lazy { java.io.File("src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt").readText() }

    @Test fun `el reloj de la barra es el de la cuenta que se ve, también cuando ya subió`() =
        assertTrue(laPantalla.contains("openedAt = floorTable?.openOrders?.firstOrNull { it.id in idsDeLaCuenta }"))

    @Test fun `en «Cuentas de la mesa» la que se ve dice «Actual» y no se toca, también cuando ya subió`() =
        assertTrue(laPantalla.contains("val esActual = cuenta.id in idsDeLaCuenta"))

    @Test fun `«Ver productos» del cobro enseña los de la cuenta, también cuando ya subió`() =
        assertTrue(laPantalla.contains("renglonesDeLaMesaParaVer(check?.takeIf { it.id in idsDeLaCuenta }"))

    /** H56: en «Mesa 4 - 2» el aviso decía «Cancelar cuenta — Mesa 4», y parecía que se cancelaba la mesa. */
    @Test fun `«Cancelar cuenta» pregunta por la cuenta que se ve, con el nombre de la barra`() =
        assertTrue(Regex("""AnularCuentaDialog\(\s*etiqueta = nombreDeLaCuenta,""").containsMatchIn(laPantalla))

    // MARK: - Con qué lectura se cobra (A10): el importe y la versión, siempre de la misma

    /** Con cuánto y con qué versión se abre el cobro. */
    private fun TestScope.seCobraCon(pantalla: TableOrderViewModel): Pair<Int, Int?> {
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        return tablet.sesion.current()!!.let { it.totalCents to it.versionVista }
    }

    @Test fun `la original se cobra diciendo la version que se leyo, aunque su separacion siga en la cola`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i3")
        assertEquals(15840 to 3, seCobraCon(pantalla))
    }

    @Test fun `sin ninguna lectura del SERVIDOR no se inventa una version`() = runTest {
        val pantalla = mesa4EnPantalla()
        separada(pantalla, "i3")
        verLaNueva(pantalla)
        assertEquals(8910 to null, seCobraCon(pantalla))
    }

    /**
     * Otra tablet separó el Pozole; ésta, con la lectura de antes, separa el Refresco con internet. Cobrar los $207.90 de su pantalla
     * con la versión de la respuesta le diría al SERVIDOR que ya sabía lo del Pozole.
     */
    @Test fun `tras separar en linea la original no se cobra con lo de antes, y releida lleva su importe y su version`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        coEvery { tablet.api.splitOrder(SUCURSAL, "o1", any()) } answers {
            tablet.cuentas.remove("o1") // la original no se alcanza a releer
            SplitOrderResponse(data = SplitOrderData(CuentaSeparada("o3", "1003", 39.6, 1)))
        }
        assertNull(separar(pantalla, "i2"))
        assertFalse(abreElCobro(pantalla))
        assertEquals(sinConfirmar, pantalla.blockedNotice.value)
        esperarHasta("terminar de leer") { !pantalla.isLoadingCheck.value }
        assertEquals("Pagar", pantalla.boton())

        tablet.cuentas["o1"] = mesa4(TACOS, total = 118.8, version = 5)
        pantalla.loadCheck()
        dice(pantalla, "Pagar $118.80")
        assertEquals(11880 to 5, seCobraCon(pantalla))
    }
}
