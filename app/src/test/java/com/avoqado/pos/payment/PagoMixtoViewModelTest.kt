package com.avoqado.pos.payment

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customerdisplay.CustomerContent
import com.avoqado.pos.customerdisplay.CustomerDisplayState
import com.avoqado.pos.giftcards.data.CobroConSaldoCoordinator
import com.avoqado.pos.giftcards.data.CobrosLocalesDeLaCuenta
import com.avoqado.pos.giftcards.data.DesenlaceDeCobro
import com.avoqado.pos.giftcards.data.PruebaDeTarjeta
import com.avoqado.pos.giftcards.data.TarjetaConsultada
import com.avoqado.pos.giftcards.data.TarjetaIdentificada
import com.avoqado.pos.maquina.EstadoDelCobro
import com.avoqado.pos.maquina.LaMaquinaAhora
import com.avoqado.pos.maquina.MaquinaDeEfectivo
import com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.EstadoDeCancelacion
import com.avoqado.pos.payment.data.IntentoDeCobroEnVuelo
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.ResultadoDeDeclaracion
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.OnlineTerminal
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.ConsultaDeEstado
import com.avoqado.pos.payment.data.ContextoDeCobro
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.domain.FormaPreparadaDeMesa
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.payment.domain.PreparacionDeMesa
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.ManualPaymentMethod
import com.avoqado.pos.payment.domain.CardChargeOutcome
import com.avoqado.pos.payment.domain.ChargeStatusProbe
import com.avoqado.pos.payment.domain.DesenlaceDeCancelacion
import com.avoqado.pos.payment.domain.RepartoDeParte
import com.avoqado.pos.payment.domain.TenderTypeOption
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa
import com.avoqado.pos.payment.presentation.tipCentsForPercent
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailPayment
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.presentation.liquidaLaMesa
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PagoMixtoViewModelTest {
    @get:Rule val main = MainDispatcherRule(StandardTestDispatcher())

    private val almacen = ViewModelStore()
    private val conectado = MutableStateFlow(true)
    private val servidor = MutableStateFlow(true)
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns conectado
        every { isServerReachable } returns servidor
        every { pedirReintento(any()) } returns Unit // D9: «Reintentar» avisa la llave de la venta
    }
    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "venue-1"
        every { userId } returns "staff-1"
    }
    private val ordenes = mockk<OrderRepository>(relaxed = true)
    private val mesas = mockk<TableServiceRepository> { coEvery { llavesEnLaCola(any(), any()) } answers { setOf(secondArg()) } }
    private val impresora = mockk<PrinterService>(relaxed = true)
    private lateinit var pantallaDelCliente: CustomerDisplayState
    private val terminal = mockk<TerminalPaymentService>(relaxed = true) {
        every { pendienteDeLaVenta(any()) } returns null
        coEvery { fetchOnlineTerminals(any()) } returns TerminalListResult.Success(
            listOf(OnlineTerminal("terminal-1", "Barra"), OnlineTerminal("terminal-2", "Caja")),
        )
    }
    private val sesion = TableSession()
    private val cancelacion = mockk<CancelacionDeCobroCoordinator>(relaxed = true)
    private val ajustes = mockk<TpvSettingsRepository>()
    private val cajas = mockk<CashDrawerRepository>(relaxed = true)
    private val area = mockk<AreaTicketRepository>(relaxed = true) {
        every { session.current() } returns null
    }
    private val reservas = linkedMapOf<String, PendingPaymentEntity>()
    private var antesDeInsertar: () -> Unit = {}
    private val dao = mockk<PendingPaymentDao>(relaxed = true) {
        coEvery { findForVenue(any(), any()) } coAnswers { reservas[secondArg()] }
        coEvery { insert(any(), any()) } coAnswers {
            antesDeInsertar()
            secondArg<(() -> Unit)?>()?.invoke()
            val fila = firstArg<PendingPaymentEntity>()
            reservas[fila.id] = fila
        }
    }

    private val efectivo = CashPaymentRepository(storage, dao)

    // El repositorio del POST persiste una captura comprobada como SYNCED antes de devolver éxito.
    private fun marcarConciliado(llave: String) {
        val reserva = reservas.getValue(llave)
        assertEquals("EN_VUELO", reserva.syncStatus)
        reservas[llave] = reserva.copy(syncStatus = "SYNCED")
    }

    // hz:b7db38c8:D2 (Codex r3 #1): otra caja juntó una cuenta en ésta mientras se abría el cobro; a este aparato el SERVIDOR le había
    // rechazado una ronda de aquélla, así que lo que falta no la trae.
    @Test fun `D2 si la cuenta unida trae una ronda rechazada no se cobra, y sin rechazos si`() = runTest {
        simularDiscoDePreparacion()
        fun trabajo(rechazados: Int) = com.avoqado.pos.core.data.sync.TrabajoSinResolver(rechazados, rechazados, setOf("ADD_ITEMS"), 0)
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-unida")) } returns trabajo(1)
        val conRechazo = modelo()
        abrir(conRechazo, detalle = cuenta().copy(cuentasUnidas = listOf("orden-unida")), prepararMedios = true)
        runCurrent()
        // Codex r4 #1: cerrada, con «Volver a la cuenta» como única salida; un error dejaba volver a las formas de pago.
        val frenada = conRechazo.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, frenada.paso)
        assertEquals(com.avoqado.pos.tables.presentation.MESA_CAMBIO_RECHAZADO, frenada.aviso)

        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-unida")) } returns trabajo(0)
        val limpia = modelo()
        abrir(limpia, detalle = cuenta().copy(cuentasUnidas = listOf("orden-unida")), prepararMedios = true)
        runCurrent()
        assertFalse(limpia.state.value is PaymentFlowState.LeyendoLaCuenta)
        assertEquals(100_000, limpia.estadoDeLaCuenta.value?.faltaCents)
    }

    @Test fun `PREPARAR efectivo parcial y elegir terminal no inicia un cobro`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()

        vm.prepararPagoDeMesa(20_000, FormaPreparadaDeMesa.Efectivo(null))
        vm.prepararPagoDeMesa(80_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))
        runCurrent()

        assertEquals(listOf(
            FormaPreparadaDeMesa.Efectivo(null),
            FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"),
        ), vm.preparacionDeMesa.value.pagos.map { it.forma })
        assertEquals(100_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
        coVerify(exactly = 0) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { impresora.openCashDrawer(any()) }
    }

    @Test fun `PREPARAR Registrar abono cobra una vez y conserva la propina de la mesa`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(20_000)
        vm.prepararPagoDeMesa(20_000, FormaPreparadaDeMesa.Efectivo(null))
        val registrado = abono("p-efectivo", 20_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            assertEquals(20_000, arg<Int>(1))
            marcarConciliado(arg(5))
            publicarSaldoTrasCobro(20_000, 80_000, listOf(registrado))
            Result.success(OrderRepository.CashPayResult("p-efectivo", null, remainingBalanceCents = 80_000, orderPaymentStatus = "PARTIAL"))
        }

        val foto = vm.preparacionDeMesa.value
        vm.registrarPreparadosDeMesa(foto)
        vm.registrarPreparadosDeMesa(foto)
        runCurrent()

        assertEquals(80_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertTrue(vm.preparacionDeMesa.value.pagos.isEmpty())
        assertEquals(20_000, vm.preparacionDeMesa.value.propinaPendienteCents)
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 20_000, any(), 0, any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    // Founder, 25-dic: las estrellas se piden ya pagado. Con «Pedir calificación» prendida, el cobro de una mesa es el mismo que apagada
    // (por eso las pruebas de abajo la llevan prendida).
    @Test fun `con Pedir calificacion prendida el cobro empieza en la propina, y al volver la recuerda`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo(pideRevision = true, pidePropina = true)
        abrir(vm, prepararMedios = true)
        runCurrent()
        assertEquals(PaymentFlowState.CollectingTip(100_000), vm.state.value)
        vm.submitTip(10_000)
        vm.alSalirSinCobrar()

        abrir(vm, prepararMedios = true)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(110_000), vm.state.value)
    }

    // Auditoría r4: sin propina recordada, los pagos ya preparados bastan para no volver a pedirla.
    @Test fun `con pagos preparados no se vuelve a pedir la propina`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo(pideRevision = true, pidePropina = true)
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.submitTip(0)
        vm.prepararPagoDeMesa(40_000, FormaPreparadaDeMesa.Efectivo(null))
        vm.alSalirSinCobrar()

        abrir(vm, prepararMedios = true)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertEquals(1, vm.preparacionDeMesa.value.pagos.size)
    }

    // Auditoría r3 #1 y de dirección: sin internet la cuenta sale del aparato; también ahí se pide la calificación (y no otra propina).
    @Test fun `al volver a la mesa sin internet la propina se recuerda`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo(pideRevision = true, pidePropina = true)
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.submitTip(10_000)
        vm.alSalirSinCobrar()
        servidor.value = false

        abrir(vm, prepararMedios = true)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(110_000), vm.state.value)

        // Al volver la red se relee la cuenta: no se piden otra vez y siguen puestas.
        servidor.value = true
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(110_000), vm.state.value)
    }

    @Test fun `sin internet el cobro de la mesa no pide la propina`() = runTest {
        simularDiscoDePreparacion()
        servidor.value = false
        val vm = modelo(pideRevision = true, pidePropina = true)
        abrir(vm, prepararMedios = true)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
    }

    @Test fun `si la red vuelve y la cuenta ya trae un pago, se cobra lo que falta`() = runTest {
        simularDiscoDePreparacion()
        servidor.value = false
        val vm = modelo(pideRevision = true, pidePropina = true)
        abrir(vm, prepararMedios = true,
            detalle = cuenta(pagado = 30_000, falta = 70_000, pagos = listOf(abono("p-otra-caja", 30_000))))
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)

        servidor.value = true
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(70_000), vm.state.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(70_000), vm.state.value)
    }

    // La app murió con el pago en vuelo. Si entró, ya llevó sus estrellas; si no entró, se fueron con el proceso y se piden otra vez.
    @Test fun `al recuperar un pago que quedo en vuelo se cobra la siguiente parte`() = runTest {
        simularDiscoDePreparacion()
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, preparacionConIntento("k-previa"), 0L))
        reservas["k-previa"] = PendingPaymentEntity(id = "k-previa", venueId = "venue-1", staffId = "staff-1", amountCents = 100_000,
            tipCents = 0, method = "CASH", paymentType = "ORDER", orderId = "orden-1", syncStatus = "SYNCED",
            q15ResultJson = """{"paymentId":"p-previo","orderId":"orden-1","amountCents":100000}""")
        val vm = modelo(pideRevision = true)
        abrir(vm, prepararMedios = true, detalle = cuenta(total = 200_000, pagado = 100_000, falta = 100_000,
            pagos = listOf(abono("p-previo", 100_000))))
        runCurrent()

        assertNull(vm.preparacionDeMesa.value.intento)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        // Auditoría r2 (hz:2ff61ccf:D3): subió con la pantalla cerrada, pero es de esta misma persona: su % sigue siendo de los $2,000.
        assertEquals(200_000, vm.currentTipPercentageBaseCents())
    }

    // Mientras no se sabe si ese pago entró, no se le pregunta nada al cliente: primero se resuelve el cobro.
    @Test fun `con un pago en duda primero se resuelve el cobro`() = runTest {
        simularDiscoDePreparacion()
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, preparacionConIntento("k-duda"), 0L))
        reservas["k-duda"] = PendingPaymentEntity(id = "k-duda", venueId = "venue-1", staffId = "staff-1", amountCents = 100_000,
            tipCents = 0, method = "CASH", paymentType = "ORDER", orderId = "orden-1", syncStatus = "PENDING")
        val vm = modelo(pideRevision = true)
        abrir(vm, prepararMedios = true)
        runCurrent()

        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        assertEquals("k-duda", vm.preparacionDeMesa.value.intento?.llave)
    }

    @Test fun `si el efectivo en vuelo no se registro se vuelve a cobrar y se dice`() = runTest {
        simularDiscoDePreparacion()
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, preparacionConIntento("k-perdida"), 0L))
        val vm = modelo(pideRevision = true)
        abrir(vm, prepararMedios = true)
        runCurrent()

        assertNull(vm.preparacionDeMesa.value.intento)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertTrue(vm.avisoPagoMixto.value.orEmpty().startsWith("El pago anterior"))
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
    }

    // Auditoría r5: lo mismo si la cuenta ya trae el abono de alguien más.
    @Test fun `si el efectivo en vuelo no se registro y la cuenta trae un abono se cobra lo que falta`() = runTest {
        simularDiscoDePreparacion()
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, preparacionConIntento("k-perdida"), 0L))
        val vm = modelo(pideRevision = true)
        abrir(vm, prepararMedios = true,
            detalle = cuenta(total = 130_000, pagado = 30_000, falta = 100_000, pagos = listOf(abono("p-otra-caja", 30_000))))
        runCurrent()

        assertNull(vm.preparacionDeMesa.value.intento)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
    }

    // La relectura tras un «no se cobró» de la tarjeta no se salta por pedir las estrellas: se cobraría con un saldo viejo.
    @Test fun `si la tarjeta en vuelo no se cobro se relee la cuenta antes de volver a cobrar`() = runTest {
        simularDiscoDePreparacion()
        val base = PreparacionDeMesa().agregar(100_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))!!
        val numero = base.pagos.single().numero
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, base.copy(
            numerosAutorizados = listOf(numero), saldoBaseEsperadoCents = 100_000,
            intento = com.avoqado.pos.payment.domain.IntentoDePagoPreparado(numero, "k-tarjeta", 100_000, 0, 100_000, operadorId = "staff-1"),
        ), 0L))
        coEvery { terminal.consultarEstado("k-tarjeta", "venue-1", any()) } returns ConsultaDeEstado(
            ChargeStatusProbe.Known("FAILED", inProgress = false, orderId = "orden-1", terminalId = "terminal-1"),
            sinRespuesta = false,
        )
        var lecturas = 0
        val vm = modelo(pideRevision = true)
        abrir(vm, prepararMedios = true, obtenerDetalle = {
            lecturas++
            Result.success(if (lecturas == 1) cuenta() else cuenta(total = 120_000, falta = 120_000))
        })
        runCurrent()

        assertEquals(2, lecturas)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(120_000), vm.state.value)
    }

    /** hz:736a17d8:D1 (Codex r3 #1): la caja dijo «yo pregunto», se cerró y al volver recupera el cobro: con su ticket, sí pregunta. */
    @Test fun `la tarjeta que liquido con la app cerrada se recupera con su ticket por calificar`() = runTest {
        simularDiscoDePreparacion()
        val base = PreparacionDeMesa().agregar(100_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))!!
        val numero = base.pagos.single().numero
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, base.copy(
            numerosAutorizados = listOf(numero), saldoBaseEsperadoCents = 100_000,
            intento = com.avoqado.pos.payment.domain.IntentoDePagoPreparado(numero, "k-tarjeta", 100_000, 0, 100_000, operadorId = "staff-1"),
        ), 0L))
        coEvery { terminal.consultarEstado("k-tarjeta", "venue-1", any()) } returns ConsultaDeEstado(
            ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = "p-1", orderId = "orden-1", terminalId = "terminal-1", receiptAccessKey = "tk"),
            sinRespuesta = false,
        )
        val vm = modelo(pideRevision = true)
        abrir(vm, prepararMedios = true, detalle = cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(
            OrderDetailPayment(id = "p-1", amount = 1000.0, status = "COMPLETED", method = "CREDIT_CARD"))))
        runCurrent()

        assertEquals("tk", (vm.state.value as PaymentFlowState.Success).receiptAccessKey)
    }

    // Opción B (founder, 29-nov): al finalizar dos efectivos juntos, un cambio por pago («$100 a quien pagó $400 con $500»).
    @Test fun `PREPARAR Finalizar con dos efectivos ensena el cambio de cada uno`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(40_000, FormaPreparadaDeMesa.Efectivo(50_000))
        vm.prepararPagoDeMesa(60_000, FormaPreparadaDeMesa.Efectivo(100_000))
        val primero = abono("p-1", 40_000)
        val segundo = abono("p-2", 60_000)
        var llamadas = 0
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            llamadas++
            if (llamadas == 1) {
                publicarSaldoTrasCobro(40_000, 60_000, listOf(primero))
                Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
            } else {
                publicarSaldoTrasCobro(100_000, 0, listOf(primero, segundo))
                Result.success(OrderRepository.CashPayResult("p-2", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
            }
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertEquals(listOf(10_000), vm.cambiosDeMesa.value.map { it.cents })
        val completado = requireNotNull(vm.consumeCompletion())
        abrir(vm, prepararMedios = true, semilla = completado.remainingBalanceCents, continuacion = true,
            detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(primero)))
        runCurrent()

        assertEquals(2, llamadas)
        // Opción B: uno por pago, nunca sumado («$100 a quien pagó $400 con $500» · «$400 a quien pagó $600 con $1,000»).
        assertEquals(listOf(10_000, 40_000), vm.cambiosDeMesa.value.map { it.cents })
        assertEquals(listOf(40_000 to 50_000, 60_000 to 100_000), vm.cambiosDeMesa.value.map { it.pagadoCents to it.recibidoCents })
    }

    // hz:52819893:D1: el dueño cambia el redondeo entre una parte y la siguiente; lo recibido del efectivo ya no alcanza.
    @Test fun `PREPARAR si el redondeo cambia a media mesa las filas que faltan vuelven a editarse`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        val redondeo = MutableStateFlow<com.avoqado.pos.payment.domain.ModoDeRedondeo?>(com.avoqado.pos.payment.domain.ModoDeRedondeo.DOWN)
        every { ajustes.cashRoundingMode } returns redondeo
        abrir(vm, semilla = 4_010, detalle = cuenta(total = 4_010, falta = 4_010), prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(2_000, FormaPreparadaDeMesa.Efectivo(null))
        vm.prepararPagoDeMesa(2_010, FormaPreparadaDeMesa.Efectivo(2_010))
        assertEquals(2, vm.preparacionDeMesa.value.pagos.size)
        val primero = abono("p-1", 2_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            publicarSaldoTrasCobro(2_000, 2_010, listOf(primero))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 2_010, orderPaymentStatus = "PARTIAL"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        val completado = requireNotNull(vm.consumeCompletion())
        // La segunda parte vuelve a leer el modo al abrirse: ahora el efectivo pide $20.50 y sólo se recibieron $20.10.
        redondeo.value = com.avoqado.pos.payment.domain.ModoDeRedondeo.UP
        abrir(vm, prepararMedios = true, semilla = completado.remainingBalanceCents, continuacion = true,
            detalle = cuenta(total = 4_010, pagado = 2_000, falta = 2_010, pagos = listOf(primero)))
        runCurrent()

        coVerify(exactly = 1) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
        val queda = vm.preparacionDeMesa.value
        assertEquals(listOf(2_010), queda.pagos.map { it.montoCents })
        assertEquals(emptyList<Long>(), queda.numerosAutorizados)
        assertNull(queda.intento)
        assertEquals("Cambió el redondeo: revisa lo recibido de este efectivo.", vm.avisoPagoMixto.value)
        assertTrue(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        // Ya no queda trabada: la fila se puede quitar (y con el lápiz, editar) para corregirla.
        vm.quitarPagoDeMesa(queda.pagos.single().numero)
        assertTrue(vm.preparacionDeMesa.value.pagos.isEmpty())
    }

    @Test fun `D1 una autorizacion que nadie continua se libera al abrir la mesa`() = runTest {
        // Codex (revisión de D1/D2): con la app cerrada entre dos filas, al volver las filas autorizadas sin intento quedaban
        // sin lápiz ni Finalizar. Al abrir la mesa sin un registro que continuar, vuelven a ser editables.
        simularDiscoDePreparacion()
        val conFila = PreparacionDeMesa().agregar(4_000, FormaPreparadaDeMesa.Efectivo(5_000))!!
        val trabada = conFila.copy(numerosAutorizados = conFila.pagos.map { it.numero })
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, trabada, 0L))
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        assertTrue(vm.preparacionDeMesa.value.numerosAutorizados.isEmpty())
        assertEquals(listOf(4_000), vm.preparacionDeMesa.value.pagos.map { it.montoCents })
    }

    // hz:3642d917:D1 (full testing D5, W7): $60 con $100 + $40 con $50; la respuesta del primero se pierde, se sube por la cola
    // y al volver «Finalizar cobro» no mandaba el segundo efectivo (ni avisaba) hasta editar la fila.
    @Test fun `D1 tras una respuesta perdida Finalizar cobra el siguiente efectivo preparado`() = runTest {
        simularDiscoDePreparacion()
        val estadoCola = MutableStateFlow<String?>("PENDING")
        every { dao.observarEstado(any()) } returns estadoCola
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(60_000, FormaPreparadaDeMesa.Efectivo(100_000))
        vm.prepararPagoDeMesa(40_000, FormaPreparadaDeMesa.Efectivo(50_000))
        val primero = abono("p-cola", 60_000)
        var llamadas = 0
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            llamadas++
            if (llamadas == 1) {
                servidor.value = false
                Result.failure(IOException("se perdió la respuesta del pago"))
            } else {
                marcarConciliado(arg(5))
                publicarSaldoTrasCobro(100_000, 0, listOf(primero, abono("p-2", 40_000)))
                Result.success(OrderRepository.CashPayResult("p-2", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
            }
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertEquals("en cola: ${vm.state.value}", PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA,
            (vm.state.value as? PaymentFlowState.LeyendoLaCuenta)?.paso)

        // La cola sube el primero (el servidor ya lo tenía) y la mesa se vuelve a abrir para lo que falta.
        val fila = reservas.values.single()
        reservas[fila.id] = fila.copy(syncStatus = "SYNCED", q15ResultJson = """{"paymentId":"p-cola","orderId":"orden-1","amountCents":60000}""")
        publicarSaldoTrasCobro(60_000, 40_000, listOf(primero))
        servidor.value = true
        estadoCola.value = "SYNCED"
        runCurrent()
        // Lo que la pantalla tiene en ese momento (Compose guarda el valor y descarta uno IGUAL que llegue después).
        val enPantalla = vm.preparacionDeMesa.value
        vm.consumeCompletion()?.let { completado ->
            abrir(vm, prepararMedios = true, semilla = completado.remainingBalanceCents, continuacion = true,
                detalle = cuenta(pagado = 60_000, falta = 40_000, pagos = listOf(primero)))
            runCurrent()
        }
        val queda = vm.preparacionDeMesa.value
        assertEquals("filas: $queda", listOf(40_000), queda.pagos.map { it.montoCents })
        assertNull("intento: $queda", queda.intento)
        assertTrue("estado: ${vm.state.value}", vm.state.value is PaymentFlowState.SelectingPaymentMethod)

        // La causa medida en la CPad: al volver a abrir, la caja lee del disco una copia IGUAL pero no la MISMA; la pantalla
        // sigue con la de antes y el registro exigía la misma copia (misma=false igual=true), así que no hacía nada.
        assertEquals(enPantalla, queda)
        assertFalse(enPantalla === queda)
        vm.registrarPreparadosDeMesa(enPantalla)
        runCurrent()

        assertEquals("cobros; estado: ${vm.state.value}; aviso: ${vm.avisoPagoMixto.value}; prep: ${vm.preparacionDeMesa.value}",
            2, llamadas)
    }

    // hz:3642d917:D2 (full testing D5, PAX): la terminal rechaza la tarjeta preparada (caja cerrada en la PAX) y el motivo se
    // pintaba en un aviso que se borra solo a los 2.6 s: el cajero, mirando la terminal, nunca sabía por qué no cobró.
    @Test fun `D2 el motivo del rechazo de la terminal en una tarjeta preparada se queda hasta Entendido`() = runTest {
        simularDiscoDePreparacion()
        coEvery { terminal.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal("terminal-1", "Barra")))
        val vm = modelo()
        abrir(vm, semilla = 5_000, detalle = cuenta(total = 5_000, falta = 5_000), prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(1_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))
        vm.prepararPagoDeMesa(4_000, FormaPreparadaDeMesa.Efectivo(5_000))
        assertEquals(2, vm.preparacionDeMesa.value.pagos.size)
        val mensaje = "En la terminal: Abre la caja antes de iniciar otra venta."
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            TerminalPaymentResult.Error(mensaje, requestId = arg(10), sinCobroNiRechazo = true)
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        val conRechazo = vm.state.value as PaymentFlowState.SelectingPaymentMethod
        assertEquals(mensaje, conRechazo.rechazoDefinitivoUltimoPago)
        assertNull(vm.avisoPagoMixto.value)
        advanceTimeBy(2_601)
        runCurrent()
        assertTrue(vm.state.value === conRechazo)
        // Nada se cobró: las dos filas siguen y se pueden corregir o volver a cobrar.
        val queda = vm.preparacionDeMesa.value
        assertEquals(listOf(1_000, 4_000), queda.pagos.map { it.montoCents })
        assertNull(queda.intento)
        assertTrue(queda.numerosAutorizados.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        vm.reconocerRechazoDefinitivoDelUltimoPago(conRechazo)
        assertNull((vm.state.value as PaymentFlowState.SelectingPaymentMethod).rechazoDefinitivoUltimoPago)
    }

    private fun TestScope.mesaConTarjetaYEfectivoPreparados(): PaymentFlowViewModel {
        simularDiscoDePreparacion()
        coEvery { terminal.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal("terminal-1", "Barra")))
        val vm = modelo()
        abrir(vm, semilla = 5_000, detalle = cuenta(total = 5_000, falta = 5_000), prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(1_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))
        vm.prepararPagoDeMesa(4_000, FormaPreparadaDeMesa.Efectivo(5_000))
        return vm
    }

    // Codex r3: una regla para todo lo que diga la terminal de la tarjeta preparada; también «ocupada» se queda hasta «Entendido».
    // Sólo la cuenta que cambió va aparte (relee la mesa con su aviso).
    @Test fun `D2 terminal ocupada tambien se queda y la cuenta que cambio no`() = runTest {
        val vm = mesaConTarjetaYEfectivoPreparados()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La terminal tiene otro cobro en curso: este cobro NO se inició.", noSeCreo = true)

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        val ocupada = vm.state.value as PaymentFlowState.SelectingPaymentMethod
        assertEquals("La terminal tiene otro cobro en curso: este cobro NO se inició.", ocupada.rechazoDefinitivoUltimoPago)
        assertNull(vm.avisoPagoMixto.value)
        vm.reconocerRechazoDefinitivoDelUltimoPago(ocupada)

        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La cuenta cambió", noSeCreo = true, cuentaCambio = true)
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertNull((vm.state.value as? PaymentFlowState.SelectingPaymentMethod)?.rechazoDefinitivoUltimoPago)
    }

    // hz:736a17d8:D6 (D3 + PAX): el banco no contestó la tarjeta preparada y el mesero declaró «Sí, no se cobró». La caja ofrecía la terminal
    // con ese intento todavía abierto y, al elegirla, se quedaba en «Cobrando…» sin mandar nada hasta cerrar la app.
    private fun TestScope.tarjetaPreparadaSinRespuesta(montoCents: Int, llaves: MutableList<String>): PaymentFlowViewModel {
        simularDiscoDePreparacion()
        val entregarLlave = seguirLlavesDeTerminal()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            llaves += arg<String>(10)
            entregarLlave(arg(10))
            TerminalPaymentResult.Undetermined("Sin respuesta", requestId = arg(10))
        }
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(montoCents, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertTrue("montaje: ${vm.state.value}", vm.state.value is PaymentFlowState.Undetermined)
        assertEquals("montaje: el intento guardado es el que se mandó", llaves.single(), vm.preparacionDeMesa.value.intento?.llave)
        return vm
    }

    /** Lo que hace el mesero para volver a cobrar: la mesa ya está de regreso con su tarjeta y toca «Finalizar cobro». */
    private fun TestScope.cobrarOtraVez(vm: PaymentFlowViewModel) {
        assertTrue("${vm.state.value}", vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
    }

    private fun salioUnaSolicitudNueva(vm: PaymentFlowViewModel, llaves: List<String>, montoCents: Int) {
        assertEquals("solicitudes; estado: ${vm.state.value}; prep: ${vm.preparacionDeMesa.value}", 2, llaves.size)
        assertEquals("cada solicitud lleva su llave", 2, llaves.distinct().size)
        assertEquals(llaves.last(), vm.preparacionDeMesa.value.intento?.llave)
        assertEquals(listOf(montoCents), vm.preparacionDeMesa.value.pagos.map { it.montoCents })
    }

    @Test fun `D6 tras declarar que la tarjeta preparada no se cobro sale una solicitud nueva`() = runTest {
        val llaves = mutableListOf<String>()
        val vm = tarjetaPreparadaSinRespuesta(100_000, llaves)
        coEvery { terminal.declararNoCobrado(llaves.single(), any(), null) } returns ResultadoDeDeclaracion.Liberada

        vm.declararNoCobrado()
        runCurrent()
        cobrarOtraVez(vm)

        salioUnaSolicitudNueva(vm, llaves, 100_000)
    }

    // Con un abono la caja sí mandaba otra vez la tarjeta, pero con la llave del intento que ya se había declarado sin cobro.
    @Test fun `D6 un abono con tarjeta declarado sin cobro no reusa su llave`() = runTest {
        val llaves = mutableListOf<String>()
        val vm = tarjetaPreparadaSinRespuesta(40_000, llaves)
        coEvery { terminal.declararNoCobrado(llaves.single(), any(), null) } returns ResultadoDeDeclaracion.Liberada

        vm.declararNoCobrado()
        runCurrent()
        cobrarOtraVez(vm)

        salioUnaSolicitudNueva(vm, llaves, 40_000)
    }

    @Test fun `D6 con el PIN del gerente la tarjeta preparada tambien se puede volver a cobrar`() = runTest {
        val llaves = mutableListOf<String>()
        val vm = tarjetaPreparadaSinRespuesta(100_000, llaves)
        coEvery { terminal.declararNoCobrado(llaves.single(), any(), null) } returns
            ResultadoDeDeclaracion.Rechazada("Pide a un gerente que ingrese su PIN.", "SUPERVISOR_AUTHORIZATION_REQUIRED")
        coEvery { terminal.declararNoCobrado(llaves.single(), any(), "1234") } returns ResultadoDeDeclaracion.Liberada

        vm.declararNoCobrado()
        runCurrent()
        assertEquals("sin el PIN nada se suelta", llaves.single(), vm.preparacionDeMesa.value.intento?.llave)
        vm.enviarPinDeGerente("1234")
        runCurrent()
        cobrarOtraVez(vm)

        salioUnaSolicitudNueva(vm, llaves, 100_000)
    }

    // Mientras el banco no contestaba, otra caja pudo abonar: lo leído antes ya no sirve para cobrar (tampoco en efectivo sin red).
    @Test fun `D6 tras declarar que no se cobro se relee la cuenta`() = runTest {
        val llaves = mutableListOf<String>()
        val vm = tarjetaPreparadaSinRespuesta(100_000, llaves)
        publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("p-otra-caja", 40_000)))
        coEvery { terminal.declararNoCobrado(llaves.single(), any(), null) } returns ResultadoDeDeclaracion.Liberada

        vm.declararNoCobrado()
        runCurrent()

        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        assertNull(vm.preparacionDeMesa.value.intento)
        assertEquals("La cuenta cambió: ahora faltan $600.00", vm.avisoPagoMixto.value)
        assertEquals("nada se manda solo", 1, llaves.size)
    }

    // Codex r1 #1: la declaración se aceptó pero su respuesta se perdió; quien se entera es la consulta de cada 5 s, y cerraba con el saldo viejo.
    @Test fun `D6 si la consulta es la que dice que no se cobro tambien se relee la cuenta`() = runTest {
        val llaves = mutableListOf<String>()
        val vm = tarjetaPreparadaSinRespuesta(100_000, llaves)
        publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("p-otra-caja", 40_000)))
        coEvery { terminal.resolveOutcome(llaves.single(), any(), any()) } returns
            TerminalPaymentResult.Error("Un cajero confirmó que no se cobró. Puedes volver a cobrar.", requestId = llaves.single())

        vm.recheckCardCharge()
        runCurrent()

        assertNull("${vm.state.value}", vm.preparacionDeMesa.value.intento)
        assertEquals("se cerró sin releer", 60_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        assertEquals("La cuenta cambió: ahora faltan $600.00", vm.avisoPagoMixto.value)
    }

    // Codex r1 #1: igual cuando la mesera pidió cancelarla y consta que no se cobró.
    @Test fun `D6 si la tarjeta preparada se cancelo tambien se relee la cuenta`() = runTest {
        val llaves = mutableListOf<String>()
        val vm = tarjetaPreparadaSinRespuesta(100_000, llaves)
        val enCurso = MutableStateFlow<EstadoDeCancelacion?>(null)
        every { terminal.contextoDe(llaves.single()) } returns
            ContextoDeCobro(llaves.single(), "venue-1", "terminal-1", "orden-1", 100_000, 0)
        every { cancelacion.registrar(any()) } returns true
        every { cancelacion.estado(llaves.single()) } returns enCurso
        vm.cancelarVenta()
        runCurrent()
        publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("p-otra-caja", 40_000)))
        enCurso.value = EstadoDeCancelacion.Cerrada()
        runCurrent()

        assertNull("${vm.state.value}", vm.preparacionDeMesa.value.intento)
        assertEquals("se cerró sin releer", 60_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
    }

    // Codex r1 #2: el envío nunca llegó al SERVIDOR y se declaró desde otra venta: queda «no se cobró» con esta llave, sin orden ni terminal.
    // Al reabrir, la mesa exigía su orden y se quedaba en «Falta confirmar el pago anterior» para siempre.
    @Test fun `D6 al reabrir una tarjeta declarada que nunca llego al servidor se puede volver a cobrar`() = runTest {
        for ((orden, terminalId, libre) in listOf(Triple(null, "", true), Triple("otra-orden", "terminal-1", false))) {
            simularDiscoDePreparacion()
            val conFila = PreparacionDeMesa().agregar(100_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))!!
            val numero = conFila.pagos.single().numero
            assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, conFila.copy(
                numerosAutorizados = listOf(numero),
                saldoBaseEsperadoCents = 100_000,
                intento = com.avoqado.pos.payment.domain.IntentoDePagoPreparado(numero, "k-tarjeta", 100_000, 0, 100_000, operadorId = "staff-1"),
            ), 0L))
            coEvery { terminal.consultarEstado("k-tarjeta", "venue-1", any()) } returns ConsultaDeEstado(
                ChargeStatusProbe.Known("FAILED", inProgress = false, outcome = "NOT_CHARGED", outcomeEvidence = "OPERATOR_RECONCILED",
                    orderId = orden, terminalId = terminalId),
                sinRespuesta = false,
            )
            // Como el servicio real: mientras guarde ese pendiente, ningún cobro de la mesa sale (Codex r2 #1).
            var pendiente: String? = "k-tarjeta"
            every { terminal.soltarSinCobro("k-tarjeta") } answers { pendiente = null }
            val enviados = mutableListOf<Pair<String, Int>>()
            coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                pendiente?.let { TerminalPaymentResult.Undetermined("Sin respuesta", requestId = it, inherited = true) }
                    ?: TerminalPaymentResult.Undetermined("Sin respuesta", requestId = arg(10)).also { enviados += arg<String>(10) to arg<Int>(1) }
            }
            val vm = modelo()
            abrir(vm, prepararMedios = true)
            runCurrent()

            assertEquals("orden $orden: ${vm.state.value}", libre, vm.preparacionDeMesa.value.intento == null)
            assertEquals("orden $orden", libre, vm.state.value == PaymentFlowState.SelectingPaymentMethod(100_000))
            vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
            runCurrent()
            assertEquals("orden $orden: ${vm.state.value}", if (libre) listOf(100_000) else emptyList<Int>(), enviados.map { it.second })
            assertTrue(enviados.none { it.first == "k-tarjeta" })
        }
    }

    @Test fun `D6 si la declaracion no se acepta el intento sigue abierto`() = runTest {
        val llaves = mutableListOf<String>()
        val vm = tarjetaPreparadaSinRespuesta(100_000, llaves)
        val enDisco = vm.preparacionDeMesa.value
        for (respuesta in listOf(
            ResultadoDeDeclaracion.SinConexion, ResultadoDeDeclaracion.SesionRenovada,
            ResultadoDeDeclaracion.Rechazada("Ese cobro sí pasó.", "ALREADY_CHARGED"),
        )) {
            coEvery { terminal.declararNoCobrado(llaves.single(), any(), null) } returns respuesta
            vm.declararNoCobrado()
            runCurrent()
            assertTrue("$respuesta: ${vm.state.value}", vm.state.value is PaymentFlowState.Undetermined)
            assertEquals("$respuesta", enDisco, vm.preparacionDeMesa.value)
        }
        assertEquals(1, llaves.size)
    }

    // El mismo hueco por «Reintentar»: el servicio regresa sin llave cuando la solicitud no salió de la caja (no se pudo guardar en disco).
    @Test fun `D6 si la tarjeta preparada no salio de la caja se puede volver a cobrar`() = runTest {
        simularDiscoDePreparacion()
        val llaves = mutableListOf<String>()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            llaves += arg<String>(10)
            if (llaves.size == 1) TerminalPaymentResult.Error("No se pudo guardar el intento. No se envió el cobro.")
            else TerminalPaymentResult.Undetermined("Sin respuesta", requestId = arg(10))
        }
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        if (vm.state.value is PaymentFlowState.Error) vm.retry()
        runCurrent()
        cobrarOtraVez(vm)

        salioUnaSolicitudNueva(vm, llaves, 100_000)
    }

    // La cuenta ya traía OTRO cobro sin confirmar: el servicio no manda la tarjeta preparada. Declarado aquél, la mesa preguntaba por el intento
    // que nunca salió (404) y se quedaba en «Falta confirmar el pago anterior», también al reabrir la app.
    @Test fun `D6 si la tarjeta espero otro cobro de la cuenta al resolverlo la mesa se puede cobrar`() = runTest {
        simularDiscoDePreparacion()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined("Sin respuesta", requestId = "solicitud-previa", inherited = true)
        coEvery { terminal.consultarEstado(any(), any(), any()) } returns ConsultaDeEstado(ChargeStatusProbe.NotFound, sinRespuesta = false)
        coEvery { terminal.declararNoCobrado("solicitud-previa", any(), null) } returns ResultadoDeDeclaracion.Liberada
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertTrue("${vm.state.value}", (vm.state.value as PaymentFlowState.Undetermined).fromPreviousSale)

        vm.declararNoCobrado()
        runCurrent()
        assertEquals("Listo, puedes cobrar", vm.previousChargeResolved.value)
        abrir(vm, prepararMedios = true)
        runCurrent()

        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertNull(vm.preparacionDeMesa.value.intento)
        assertEquals(listOf(100_000), vm.preparacionDeMesa.value.pagos.map { it.montoCents })
    }

    @Test fun `PREPARAR Finalizar envia la propina solo al segundo pago autorizado`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(20_000)
        vm.prepararPagoDeMesa(20_000, FormaPreparadaDeMesa.Efectivo(null))
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))
        val registrado = abono("p-efectivo", 20_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            assertEquals(20_000, arg<Int>(1))
            marcarConciliado(arg(5))
            publicarSaldoTrasCobro(20_000, 80_000, listOf(registrado))
            Result.success(OrderRepository.CashPayResult("p-efectivo", null, remainingBalanceCents = 80_000, orderPaymentStatus = "PARTIAL"))
        }
        val entregarLlave = seguirLlavesDeTerminal()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            entregarLlave(arg(10))
            TerminalPaymentResult.Error("Rechazada", requestId = arg(10))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        val completado = requireNotNull(vm.consumeCompletion())
        abrir(vm, prepararMedios = true, semilla = completado.remainingBalanceCents, continuacion = true,
            detalle = cuenta(pagado = 20_000, falta = 80_000, pagos = listOf(registrado)))
        runCurrent()
        coVerify(exactly = 1) { ordenes.recordCashPayment("orden-1", 20_000, any(), 0, any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
        coVerify(exactly = 1) { terminal.sendPaymentToTerminal("terminal-1", 80_000, 20_000, any(), "orden-1", any(), any(), any(), any(), 80_000, any()) }
        assertEquals(listOf("p-efectivo"), vm.estadoDeLaCuenta.value?.pagos?.map { it.paymentId })
        assertEquals(20_000, vm.preparacionDeMesa.value.propinaPendienteCents)
        assertEquals(listOf(100_000), vm.preparacionDeMesa.value.pagos.map { it.montoCents })
        assertNull(vm.preparacionDeMesa.value.intento)
    }

    @Test fun `PREPARAR dos abonos incompletos requieren elegir cuál registrar`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(20_000, FormaPreparadaDeMesa.Efectivo(null))
        vm.prepararPagoDeMesa(30_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))
        val foto = vm.preparacionDeMesa.value
        val registrado = abono("p-efectivo", 20_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            publicarSaldoTrasCobro(20_000, 80_000, listOf(registrado))
            Result.success(OrderRepository.CashPayResult("p-efectivo", null, remainingBalanceCents = 80_000, orderPaymentStatus = "PARTIAL"))
        }

        vm.registrarPreparadosDeMesa(foto)
        runCurrent()
        assertEquals(foto, vm.preparacionDeMesa.value)
        assertTrue(reservas.isEmpty())

        vm.registrarPreparadosDeMesa(foto, numeroDeAbono = foto.pagos.first().numero)
        runCurrent()

        assertEquals(30_000, vm.preparacionDeMesa.value.pagos.single().montoCents)
        assertEquals(80_000, vm.consumeCompletion()?.remainingBalanceCents)
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 20_000, any(), 0, any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        coVerify(exactly = 0) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `PREPARAR mesa conocida abierta sin red guarda la parte pero no la registra`() = runTest {
        simularDiscoDePreparacion()
        servidor.value = false
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(20_000, FormaPreparadaDeMesa.Efectivo(null))
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        assertEquals(100_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertEquals(20_000, vm.preparacionDeMesa.value.pagos.single().montoCents)
        assertNull(vm.preparacionDeMesa.value.intento)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
        coVerify(exactly = 0) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }

        servidor.value = true
        runCurrent()
        assertEquals(20_000, vm.preparacionDeMesa.value.pagos.single().montoCents)
        coVerify(exactly = 1) { mesas.getOrderDetail("venue-1", "orden-1") }
        assertTrue(reservas.isEmpty())
    }

    private val tocaFinalizar = "Sin conexión: toca «Finalizar cobro» y se guarda en este aparato."
    private val unaSolaForma = "Sin conexión: cobra el total con una sola forma de pago"

    /** H52: con un solo efectivo por el total, el aviso pedía «una sola forma de pago», y ya lo era. */
    @Test fun `PREPARAR un solo efectivo por todo sin red dice que falta tocar Finalizar cobro, y ese toque lo guarda una vez`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(null))
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { servidor.value = false; Result.failure(IOException("sin respuesta")) }
        val llaves = mutableListOf<String?>()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            llaves += arg<String?>(5)
            Result.failure(IOException("sin respuesta"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        // No se pudo leer la cuenta: no se apartó ni se mandó nada.
        assertEquals("No se pudo consultar la cuenta. Revisa la conexión antes de registrar.", vm.avisoPagoMixto.value)
        assertTrue(reservas.isEmpty())
        assertTrue(llaves.isEmpty())
        vm.descartarAvisoPagoMixto()
        runCurrent()
        assertEquals(tocaFinalizar, vm.avisoPagoMixto.value)

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertEquals(llaves.single(), reservas.values.single { it.syncStatus == "PENDING" && it.amountCents == 100_000 }.id)
        assertEquals(1, reservas.size)
    }

    @Test fun `PREPARAR lo que sin red no se puede registrar sigue pidiendo una sola forma de pago`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        servidor.value = false
        runCurrent()
        assertEquals(unaSolaForma, vm.avisoPagoMixto.value) // sin nada preparado
        vm.prepararPagoDeMesa(40_000, FormaPreparadaDeMesa.Efectivo(null))
        runCurrent()
        assertEquals(unaSolaForma, vm.avisoPagoMixto.value) // no cubre todo
        vm.prepararPagoDeMesa(60_000, FormaPreparadaDeMesa.Efectivo(null))
        runCurrent()
        assertEquals(unaSolaForma, vm.avisoPagoMixto.value) // cubre todo, pero son dos
        servidor.value = true
        runCurrent()
        assertNull(vm.avisoPagoMixto.value)
    }

    @Test fun `PREPARAR una tarjeta por todo sin red no dice que se guarda aqui`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))
        servidor.value = false
        runCurrent()
        assertEquals(unaSolaForma, vm.avisoPagoMixto.value)
    }

    @Test fun `PREPARAR un pago de otra caja detiene el registro aun si su saldo coincide`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(null))
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(
            cuenta(total = 110_000, pagado = 10_000, falta = 100_000, pagos = listOf(abono("p-otra-caja", 10_000)))
        )

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        assertEquals(listOf("p-otra-caja"), vm.estadoDeLaCuenta.value?.pagos?.map { it.paymentId })
        assertEquals(100_000, vm.preparacionDeMesa.value.pagos.single().montoCents)
        assertNull(vm.preparacionDeMesa.value.intento)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
    }

    // hz:0e17ea18:D2: A prepara $100 en una mesa de $1,000; mientras no la ve, B (otro usuario en este aparato u otra caja) registra
    // $100 de esa cuenta. Cuando A vuelve, la cuenta ya trae el pago de B y el candado de «la cuenta cambió» (que sólo compara contra
    // la lectura en pantalla) ya no lo ve: antes A cobraba otros $100.
    private fun kotlinx.coroutines.test.TestScope.prepararYQueOtroCobre(montos: List<Int> = listOf(10_000)): PaymentFlowViewModel {
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        montos.forEach { vm.prepararPagoDeMesa(it, FormaPreparadaDeMesa.Efectivo(null)) }
        assertEquals(emptySet<String>(), vm.preparacionDeMesa.value.pagosVistosIds)
        val vuelta = modelo()
        abrir(vuelta, detalle = cuenta(pagado = 10_000, falta = 90_000, pagos = listOf(abono("p-de-b", 10_000))), prepararMedios = true)
        return vuelta
    }

    @Test fun `D2 P1 un pago que otro registro despues de preparar no se cobra y avisa`() = runTest {
        simularDiscoDePreparacion()
        val vuelta = prepararYQueOtroCobre()
        runCurrent()

        vuelta.registrarPreparadosDeMesa(vuelta.preparacionDeMesa.value)
        runCurrent()

        assertEquals("Mientras tanto se cobraron \$100.00 de esta cuenta. Revisa que no sea uno de estos pagos.", vuelta.avisoPagoMixto.value)
        assertEquals(10_000, vuelta.preparacionDeMesa.value.pagos.single().montoCents)
        assertNull(vuelta.preparacionDeMesa.value.intento)
        coVerify(exactly = 0) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
    }

    @Test fun `D2 P1 Son otros pagos deja cobrar el preparado una sola vez`() = runTest {
        simularDiscoDePreparacion()
        val vuelta = prepararYQueOtroCobre()
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            publicarSaldoTrasCobro(20_000, 80_000, listOf(abono("p-de-b", 10_000), abono("p-de-a", 10_000)))
            Result.success(OrderRepository.CashPayResult("p-de-a", null, remainingBalanceCents = 80_000, orderPaymentStatus = "PARTIAL"))
        }

        vuelta.confirmarPagosDeOtros(setOf("p-de-b"))
        assertEquals(setOf("p-de-b"), vuelta.preparacionDeMesa.value.pagosVistosIds)
        vuelta.registrarPreparadosDeMesa(vuelta.preparacionDeMesa.value)
        runCurrent()

        coVerify(exactly = 1) { ordenes.recordCashPayment("orden-1", 10_000, any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
    }

    @Test fun `D2 Son otros pagos solo da por revisado lo que el mesero tenia en pantalla`() = runTest {
        // Codex promesa r1 #5: un pago que llega después de pintar la pantalla se sigue avisando.
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(10_000, FormaPreparadaDeMesa.Efectivo(null))
        val vuelta = modelo()
        abrir(vuelta, detalle = cuenta(pagado = 15_000, falta = 85_000,
            pagos = listOf(abono("p-de-b", 10_000), abono("p-de-c", 5_000))), prepararMedios = true)
        runCurrent()

        vuelta.confirmarPagosDeOtros(setOf("p-de-b", "p-que-no-existe"))

        val plan = vuelta.preparacionDeMesa.value
        assertEquals(setOf("p-de-b"), plan.pagosVistosIds)
        assertEquals(5_000, plan.cobradoPorOtrosCents(vuelta.estadoDeLaCuenta.value!!.pagos))
    }

    // Codex código r1: sin esta prueba, quitar la foto de los pagos que la cuenta YA traía al preparar no rompía nada.
    @Test fun `D2 P1 un abono que ya estaba antes de preparar no dispara el aviso`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, detalle = cuenta(pagado = 5_000, falta = 95_000, pagos = listOf(abono("p-previo", 5_000))), prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(10_000, FormaPreparadaDeMesa.Efectivo(null))
        assertEquals(setOf("p-previo"), vm.preparacionDeMesa.value.pagosVistosIds)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            publicarSaldoTrasCobro(15_000, 85_000, listOf(abono("p-previo", 5_000), abono("p-de-a", 10_000)))
            Result.success(OrderRepository.CashPayResult("p-de-a", null, remainingBalanceCents = 85_000, orderPaymentStatus = "PARTIAL"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        assertNull(vm.avisoPagoMixto.value)
        coVerify(exactly = 1) { ordenes.recordCashPayment("orden-1", 10_000, any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
    }

    @Test fun `D2 el abono que registro el mismo mesero no dispara el aviso`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(20_000, FormaPreparadaDeMesa.Efectivo(null))
        vm.prepararPagoDeMesa(30_000, FormaPreparadaDeMesa.Efectivo(null))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            publicarSaldoTrasCobro(20_000, 80_000, listOf(abono("p-propio", 20_000)))
            Result.success(OrderRepository.CashPayResult("p-propio", null, remainingBalanceCents = 80_000, orderPaymentStatus = "PARTIAL"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value, vm.preparacionDeMesa.value.pagos.first().numero)
        runCurrent()

        val plan = vm.preparacionDeMesa.value
        assertEquals(listOf(30_000), plan.pagos.map { it.montoCents })
        assertEquals(setOf("p-propio"), plan.pagosVistosIds)
        assertEquals(0, plan.cobradoPorOtrosCents(vm.estadoDeLaCuenta.value!!.pagos))
    }

    // hz:b7db38c8:D2 (Codex r5 #1): otra caja junta una cuenta con algo rechazado mientras el pago está preparado, y el saldo coincide.
    @Test fun `D2 PREPARAR una cuenta unida con algo rechazado detiene el registro aun si su saldo coincide`() = runTest {
        simularDiscoDePreparacion()
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-unida")) } returns
            com.avoqado.pos.core.data.sync.TrabajoSinResolver(1, 1, setOf("ADD_ITEMS"), 0)
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(null))
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(total = 100_000, falta = 100_000).copy(cuentasUnidas = listOf("orden-unida")))

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        val frenada = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, frenada.paso)
        assertEquals(com.avoqado.pos.tables.presentation.MESA_CAMBIO_RECHAZADO, frenada.aviso)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
    }

    // D1 (Codex v12 clientes r1 #4): la sesión de caja del efectivo preparado se toma al tocar «Finalizar», antes de leer la cuenta.
    // Si mientras se lee la cuenta se firma A y la tablet adopta B, el intento conserva A y el cobro se detiene: nunca se registra en B.
    @Test fun `D1 Finalizar un efectivo preparado no toma la sesion que se abrio mientras leia la cuenta`() = runTest {
        simularDiscoDePreparacion()
        val sesionA = com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity(id = "srv-A", venueId = "venue-1",
            deviceName = "Caja", openedByStaffId = "staff-1", openedByName = "Cajera", openedAt = 1L, startingAmountCents = 0, status = "OPEN")
        var abierta = sesionA
        coEvery { cajas.getOpenSession() } coAnswers { abierta }
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(20_000, FormaPreparadaDeMesa.Efectivo(50_000))
        val leyendo = CompletableDeferred<Unit>()
        val contestar = CompletableDeferred<Unit>()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers {
            leyendo.complete(Unit)
            contestar.await()
            Result.success(cuenta(total = 100_000, falta = 100_000))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertTrue(leyendo.isCompleted)
        abierta = sesionA.copy(id = "srv-B", openedAt = 2L)
        contestar.complete(Unit)
        runCurrent()

        assertNull(vm.preparacionDeMesa.value.intento)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }

        // Codex v12 clientes r2 B1 (por diseño): la fila preparada conserva importe y recibido, y el SEGUNDO toque es otro toque, con B
        // abierta y la cajera avisada: registra UNA vez, con llave nueva, y nada del intento viejo se envía.
        val fila = vm.preparacionDeMesa.value.pagos.single()
        assertEquals(20_000, fila.montoCents)
        assertEquals(FormaPreparadaDeMesa.Efectivo(50_000), fila.forma)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 100_000, falta = 100_000))
        every { cajas.cajaDelCobroParaElServidor(any(), any()) } answers { firstArg() }
        val llaves = mutableListOf<String>()
        val cajasEnviadas = mutableListOf<String?>()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            llaves += arg<String>(5)
            cajasEnviadas += arg<String?>(12)
            marcarConciliado(arg(5))
            publicarSaldoTrasCobro(20_000, 80_000, listOf(abono("p-b", 20_000)))
            Result.success(OrderRepository.CashPayResult("p-b", null, remainingBalanceCents = 80_000, orderPaymentStatus = "PARTIAL"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        assertEquals(1, llaves.size)
        assertEquals(listOf("srv-B"), cajasEnviadas)
        assertEquals(listOf(llaves.single()), reservas.keys.toList())
    }

    // hz:52819893:D3: el efectivo preparado viaja con lo que faltaba al leer la cuenta, igual que la tarjeta del pago mixto.
    @Test fun `D3 el efectivo preparado manda lo que faltaba al leer la cuenta`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(150_000))
        val registrado = abono("p-1", 100_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            publicarSaldoTrasCobro(100_000, 0, listOf(registrado))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 100_000, any(), 0, any(), any(), any(), any(), any(), any(), any(), any(), any(),
                expectedRemainingCents = 100_000)
        }
        assertEquals(listOf(50_000), vm.cambiosDeMesa.value.map { it.cents })
    }

    // hz:52819893:D3: otra caja abonó entre la lectura y el cobro. El SERVIDOR no recortó ni registró (409): no se abre el cajón, no se
    // anuncia cambio (el cajero todavía tiene el billete) y la mesa se relee con lo que de verdad falta.
    @Test fun `D3 si otra caja abono en medio no se abre el cajon ni se anuncia cambio y se relee la mesa`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(150_000))
        val otraCaja = abono("p-otra-caja", 20_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            publicarSaldoTrasCobro(20_000, 80_000, listOf(otraCaja))
            Result.failure(OrderRepository.ServerException(409,
                "La cuenta M-1 cambió mientras se cobraba: otra caja abonó y ahora falta \$800.00. No se registró este efectivo. " +
                    "Vuelve a revisar la cuenta.", codigo = "ORDER_BALANCE_CHANGED"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 100_000, any(), 0, any(), any(), any(), any(), any(), any(), any(), any(), any(),
                expectedRemainingCents = 100_000)
        }
        coVerify(exactly = 0) { impresora.openCashDrawer(any()) }
        assertTrue(vm.cambiosDeMesa.value.isEmpty())
        assertEquals(80_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertEquals(listOf("p-otra-caja"), vm.estadoDeLaCuenta.value?.pagos?.map { it.paymentId })
        val aviso = requireNotNull(vm.avisoPagoMixto.value)
        assertTrue(aviso, aviso.startsWith("La cuenta cambió: ahora faltan") && aviso.contains("800"))
        assertTrue(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        // La fila preparada sigue ahí para corregirla; nada quedó autorizado ni en vuelo.
        assertEquals(100_000, vm.preparacionDeMesa.value.pagos.single().montoCents)
        assertNull(vm.preparacionDeMesa.value.intento)
        assertEquals(emptyList<Long>(), vm.preparacionDeMesa.value.numerosAutorizados)
    }

    // hz:14c40593:D4 (H18): lo mismo si en medio otra tablet SEPARÓ la mesa: nadie abonó, la cuenta vale menos. Antes de aquel freno el
    // SERVIDOR registraba $118.80 y la pantalla decía «Cambio $128.70».
    @Test fun `H18 el efectivo de una mesa que otra tablet acaba de separar no se registra y dice lo que quedo`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, semilla = 24_750, detalle = cuenta(total = 24_750, falta = 24_750), prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(24_750, FormaPreparadaDeMesa.Efectivo(null))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 11_880, falta = 11_880))
            Result.failure(OrderRepository.ServerException(409, "La cuenta M-1 cambió mientras se cobraba", codigo = "ORDER_BALANCE_CHANGED"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 24_750, any(), 0, any(), any(), any(), any(), any(), any(), any(), any(), any(),
                expectedRemainingCents = 24_750)
        }
        coVerify(exactly = 0) { impresora.openCashDrawer(any()) }
        assertTrue(vm.cambiosDeMesa.value.isEmpty())
        assertEquals(11_880, vm.estadoDeLaCuenta.value?.faltaCents)
        val aviso = requireNotNull(vm.avisoPagoMixto.value)
        assertTrue(aviso, aviso.startsWith("La cuenta cambió: ahora faltan") && aviso.contains("118.80"))
        assertTrue(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        assertNull(vm.preparacionDeMesa.value.intento)
    }

    // Codex D3 #1: la app murió entre borrar el apartado del efectivo rechazado y limpiar el intento de la mesa. Nada local puede ya
    // mandar ese efectivo (su apartado no existe): al abrir, la mesa vuelve a cobrarse en vez de quedar en «Falta confirmar».
    @Test fun `D3 un intento cuyo apartado ya se borro tras el rechazo deja la mesa cobrable al abrirla`() = runTest {
        simularDiscoDePreparacion()
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, preparacionConIntento("k-rechazada"), 0L))
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()

        assertNull(vm.preparacionDeMesa.value.intento)
        assertEquals(emptyList<Long>(), vm.preparacionDeMesa.value.numerosAutorizados)
        assertEquals(listOf(100_000), vm.preparacionDeMesa.value.pagos.map { it.montoCents })
        assertTrue(vm.state.value.toString(), vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        assertEquals("El pago anterior no se registró. Revisa la cuenta antes de cobrar.", vm.avisoPagoMixto.value)
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    // hz:b7db38c8:D2 (Codex r5 #2): el mismo regreso, pero la cuenta trae unida otra con algo rechazado: no vuelve a las formas de pago.
    @Test fun `D2 un intento sin apartado no vuelve a las formas de pago si la cuenta unida trae algo rechazado`() = runTest {
        simularDiscoDePreparacion()
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-unida")) } returns
            com.avoqado.pos.core.data.sync.TrabajoSinResolver(1, 1, setOf("ADD_ITEMS"), 0)
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, preparacionConIntento("k-rechazada"), 0L))
        val vm = modelo()
        abrir(vm, detalle = cuenta().copy(cuentasUnidas = listOf("orden-unida")), prepararMedios = true)
        runCurrent()

        assertNull(vm.preparacionDeMesa.value.intento)
        val frenada = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, frenada.paso)
        assertEquals(com.avoqado.pos.tables.presentation.MESA_CAMBIO_RECHAZADO, frenada.aviso)
    }

    // Control de lo anterior: si el apartado SIGUE en el aparato (la cola todavía puede mandarlo), la mesa espera como hoy.
    @Test fun `D3 un intento cuyo apartado sigue en el aparato espera su confirmacion como hoy`() = runTest {
        simularDiscoDePreparacion()
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, preparacionConIntento("k-viva"), 0L))
        reservas["k-viva"] = PendingPaymentEntity(id = "k-viva", venueId = "venue-1", staffId = "staff-1", amountCents = 100_000,
            tipCents = 0, method = "CASH", paymentType = "ORDER", orderId = "orden-1", syncStatus = "EN_VUELO")
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()

        assertEquals("k-viva", vm.preparacionDeMesa.value.intento?.llave)
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
    }

    // Control: sin fila pero la cuenta trae un pago nuevo de SU importe (un cobro sin apartado que sí entró): no se suelta; espera.
    @Test fun `D3 un intento sin fila cuya cuenta ya trae un pago de su importe espera su confirmacion`() = runTest {
        simularDiscoDePreparacion()
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, preparacionConIntento("k-sin-apartado"), 0L))
        val vm = modelo()
        abrir(vm, prepararMedios = true, detalle = cuenta(total = 200_000, pagado = 100_000, falta = 100_000,
            pagos = listOf(abono("p-quizas-mio", 100_000))))
        runCurrent()

        assertEquals("k-sin-apartado", vm.preparacionDeMesa.value.intento?.llave)
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
    }

    // Codex D3 #2: un método del negocio que cuenta como efectivo de cajón no lleva el saldo leído: su apartado no se borra tras un
    // rechazo (sólo el efectivo puro), así que un 409 lo dejaría vivo para un «Sí se cobró». Conserva el comportamiento de antes.
    @Test fun `D3 un metodo del negocio no manda lo que faltaba`() = runTest {
        simularDiscoDePreparacion()
        val vale = TenderTypeOption("vale", 1, "Vale", false, "OTHER", false, "MORE", 0, opensCashDrawer = true)
        val vm = modelo(tiposDePago = listOf(vale))
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Otro(ManualPaymentChoice.Tender(vale)))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            publicarSaldoTrasCobro(100_000, 0, listOf(abono("p-vale", 100_000).copy(method = "OTHER")))
            Result.success(OrderRepository.CashPayResult("p-vale", null, recordedAmountCents = 100_000, remainingBalanceCents = 0,
                orderPaymentStatus = "PAID"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 100_000, any(), any(), any(), any(), null, vale, any(), any(), any(), any(), any(),
                expectedRemainingCents = null)
        }
    }

    // Codex D3 #3: otra caja LIQUIDÓ la mesa antes del envío. El SERVIDOR contesta «Order is already paid» (400, antes de D3): no se
    // abre el cajón, no se anuncia cambio y se relee la cuenta, que ya no se ofrece para cobrar.
    @Test fun `D3 si otra caja liquido la mesa no se abre el cajon y se relee la cuenta pagada`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(150_000))
        val otraCaja = abono("p-otra-caja", 100_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            publicarSaldoTrasCobro(100_000, 0, listOf(otraCaja))
            Result.failure(OrderRepository.ServerException(400, "Order is already paid"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        coVerify(exactly = 0) { impresora.openCashDrawer(any()) }
        assertTrue(vm.cambiosDeMesa.value.isEmpty())
        assertEquals(true, vm.estadoDeLaCuenta.value?.pagada)
        // D6 (CPad, WARN 1): la cuenta pagada se dice con el texto largo y su única salida es «Volver a Mesas» (CERRADA), sin el
        // «Reintentar» del error rojo, que no hacía nada.
        val cerrada = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, cerrada.paso)
        assertEquals(com.avoqado.pos.core.data.network.ServerErrorText.CUENTA_YA_PAGADA, cerrada.aviso)
        assertNull(vm.preparacionDeMesa.value.intento)
    }

    /** hz:77a30fe8:D8: el SERVIDOR contesta 401 al efectivo de la mesa. [sesionCerrada]: la sucursal se suspendió y quien la renueva ya cerró la sesión. */
    private fun TestScope.mesaCuyoEfectivoRecibe401(sesionCerrada: Boolean): PaymentFlowViewModel {
        simularDiscoDePreparacion()
        coEvery { dao.enVueloDeTodas() } answers { reservas.values.filter { it.syncStatus == "EN_VUELO" } }
        coEvery { dao.descartarReservaRechazada(any()) } answers { if (reservas.remove(firstArg<String>()) == null) 0 else 1 }
        coEvery { dao.enVueloAPendiente(any()) } answers {
            reservas.computeIfPresent(firstArg()) { _, f -> f.copy(syncStatus = "PENDING") }; 1
        }
        var sucursal: String? = "venue-1"
        every { storage.venueId } answers { sucursal }
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(150_000))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            assertEquals("apartado antes de salir", "EN_VUELO", reservas.getValue(arg(5)).syncStatus)
            if (sesionCerrada) sucursal = null
            Result.failure(OrderRepository.ServerException(401, "Esta sucursal está suspendida."))
        }
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        if (sesionCerrada) sucursal = "venue-b" // la cajera entra en otra sucursal de su cuenta
        return vm
    }

    // Codex r2 #1: un 4xx borra el apartado de la mesa. Con la sesión ya cerrada nadie puede volver a cobrarla: el billete ya se recibió.
    @Test fun `D8 el 401 del corte no borra el efectivo de la mesa - sube desde B con su misma llave`() = runTest {
        mesaCuyoEfectivoRecibe401(sesionCerrada = true)

        val apartada = reservas.values.single()
        assertEquals("EN_VUELO", apartada.syncStatus)
        assertEquals("soltada: el barrido de B la da por cobrada", 1, efectivo.darPorCobradasLasAbandonadas())
        assertEquals("la misma fila (llave, sucursal, cuenta e importe)", apartada.copy(syncStatus = "PENDING"), reservas.values.single())
        assertEquals(listOf("venue-1", "orden-1", 100_000), listOf(apartada.venueId, apartada.orderId, apartada.amountCents))
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 100_000, any(), 0, any(), apartada.id, any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    // Control: con la sesión viva la CAJERA sigue en la mesa y decide ella; el 401 se trata como hoy.
    @Test fun `D8 el mismo 401 con la sesion viva borra el apartado y vuelve a las formas de pago como hoy`() = runTest {
        val vm = mesaCuyoEfectivoRecibe401(sesionCerrada = false)

        assertTrue(reservas.isEmpty())
        assertEquals(0, efectivo.darPorCobradasLasAbandonadas())
        assertTrue(vm.state.value.toString(), vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        assertEquals(listOf(100_000), vm.preparacionDeMesa.value.pagos.map { it.montoCents })
        assertNull(vm.preparacionDeMesa.value.intento)
        assertTrue(requireNotNull(vm.avisoPagoMixto.value).isNotBlank())
    }

    // R1: la suspensión contesta la CONSULTA de la cuenta, antes de que haya efectivo apartado. Nada lo guarda: se lo dice a la CAJERA.
    @Test fun `D8 si la sesion se cierra mientras se consulta la cuenta el aviso pide revisarla`() = runTest {
        simularDiscoDePreparacion()
        val sucursales = mutableListOf(StoredVenue(id = "venue-1", name = "Centro"), StoredVenue(id = "venue-b", name = "Norte"))
        every { storage.venuesList } answers { sucursales }
        every { storage.venueName } returns "Centro"
        val vm = modelo()
        abrir(vm, prepararMedios = true)
        runCurrent()
        val alCerrarse = requireNotNull(PaymentOverlayState.avisoSiSeCierraLaSesion)
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(150_000))
        assertNull("preparar no es registrar", alCerrarse())

        val lectura = CompletableDeferred<Result<OrderDetail>>()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { lectura.await() }
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertTrue("todavía sin apartado", reservas.isEmpty())
        assertEquals("Estabas cobrando una cuenta de Centro: revisa si quedó pagada antes de volver a cobrarla.", alCerrarse())
        sucursales.removeAt(1)
        assertEquals("Estabas cobrando una cuenta: revisa si quedó pagada antes de volver a cobrarla.", alCerrarse())

        lectura.complete(Result.failure(IOException("401")))
        runCurrent()
        assertNull("ya contestó", alCerrarse())
    }

    // hz:52819893:D6 #1 (Codex D3 r2 #3): B liquidó la mesa, a A le llega el 400 «ya está pagada» y la red se cae antes de releer. Antes la
    // pantalla seguía en «Por pagar $1,000» y otro «Finalizar» mandaba otra llave a la cola, que el SERVIDOR registra sobre la cuenta
    // cerrada (lo ya capturado nunca se rechaza): la misma deuda pagada dos veces. Ahora espera a releer la cuenta.
    @Test fun `D6 tras ya esta pagada sin red no se vuelve a cobrar con el saldo viejo`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true, obtenerDetalle = soloConRed(cuenta()))
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(150_000))
        var envios = 0
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            envios++
            if (envios == 1) {
                servidor.value = false
                Result.failure(OrderRepository.ServerException(400, "Order is already paid"))
            } else Result.failure(IOException("sin red"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        val espera = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, espera.paso)
        assertEquals(com.avoqado.pos.core.data.network.ServerErrorText.CUENTA_YA_PAGADA, espera.aviso)
        assertNull(vm.estadoDeLaCuenta.value)
        coVerify(exactly = 0) { impresora.openCashDrawer(any()) }

        // El segundo toque no tiene con qué cobrar.
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertEquals(1, envios)

        // Codex r1 #3: «Reintentar» todavía sin red no se lleva la explicación.
        vm.retry()
        runCurrent()
        val otraVez = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, otraVez.paso)
        assertEquals(com.avoqado.pos.core.data.network.ServerErrorText.CUENTA_YA_PAGADA, otraVez.aviso)
        assertNull(vm.estadoDeLaCuenta.value)

        // Vuelve la red y «Reintentar» relee: la cuenta ya está pagada, como cuando la relectura alcanzaba.
        servidor.value = true
        publicarSaldoTrasCobro(100_000, 0, listOf(abono("p-otra-caja", 100_000)))
        vm.retry()
        runCurrent()
        val cerrada = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, cerrada.paso)
        assertEquals(com.avoqado.pos.core.data.network.ServerErrorText.CUENTA_YA_PAGADA, cerrada.aviso)
        assertEquals(1, envios)
    }

    // D6 #1, la misma familia con el 409 de D3: otra caja abonó, la red se cae antes de releer. El saldo de la pantalla ya es viejo.
    @Test fun `D6 tras la cuenta cambio sin red se espera a releer y luego se cobra lo que de verdad falta`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true, obtenerDetalle = soloConRed(cuenta()))
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(150_000))
        var envios = 0
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            envios++
            servidor.value = false
            Result.failure(OrderRepository.ServerException(409, "La cuenta M-1 cambió mientras se cobraba: otra caja abonó y ahora falta " +
                "\$800.00. No se registró este efectivo. Vuelve a revisar la cuenta.", codigo = "ORDER_BALANCE_CHANGED"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        val espera = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, espera.paso)
        assertTrue(espera.aviso.orEmpty(), espera.aviso.orEmpty().contains("No se registró este efectivo"))
        assertNull(vm.estadoDeLaCuenta.value)
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertEquals(1, envios)

        servidor.value = true
        publicarSaldoTrasCobro(20_000, 80_000, listOf(abono("p-otra-caja", 20_000)))
        vm.retry()
        runCurrent()
        assertEquals(80_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertTrue(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        // La fila preparada sigue ahí para corregirla.
        assertEquals(100_000, vm.preparacionDeMesa.value.pagos.single().montoCents)
        assertNull(vm.preparacionDeMesa.value.intento)
    }

    // D6 #1: la tarjeta preparada vuelve con «la cuenta cambió» y la red se cae. Sin relectura se podía cambiar la fila a efectivo y
    // cobrar sin red el saldo viejo. Tampoco: espera a releer.
    @Test fun `D6 la tarjeta preparada con la cuenta cambio sin red tambien espera a releer`() = runTest {
        val vm = mesaConTarjetaYEfectivoPreparados()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { soloConRed(cuenta(total = 5_000, falta = 5_000))() }
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            servidor.value = false
            TerminalPaymentResult.Error("La cuenta cambió", noSeCreo = true, cuentaCambio = true)
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        val espera = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, espera.paso)
        assertEquals("La cuenta cambió", espera.aviso)
        assertNull(vm.estadoDeLaCuenta.value)
    }

    // D6 (Codex r3): A reabre la mesa con su tarjeta en duda. El POS lee la cuenta («Por pagar $1,000»), B abona, y la consulta de la
    // tarjeta contesta «no se cobró» justo cuando se cae la red. Antes se volvía al selector con la lectura de ANTES y se podía cobrar el
    // total en efectivo sin red. Ahora esa lectura no sirve: se relee y, sin red, queda en «Reintentar» con el motivo.
    @Test fun `D6 al reabrir una tarjeta que no se cobro se relee la cuenta antes de cobrar`() = runTest {
        simularDiscoDePreparacion()
        val conFila = PreparacionDeMesa().agregar(100_000, FormaPreparadaDeMesa.Tarjeta("terminal-1", "Barra"))!!
        val numero = conFila.pagos.single().numero
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, conFila.copy(
            numerosAutorizados = listOf(numero),
            saldoBaseEsperadoCents = 100_000,
            intento = com.avoqado.pos.payment.domain.IntentoDePagoPreparado(numero, "k-tarjeta", 100_000, 0, 100_000, operadorId = "staff-1"),
        ), 0L))
        coEvery { terminal.consultarEstado("k-tarjeta", "venue-1", any()) } coAnswers {
            servidor.value = false
            ConsultaDeEstado(ChargeStatusProbe.Known("FAILED", inProgress = false, orderId = "orden-1", terminalId = "terminal-1"),
                sinRespuesta = false)
        }
        val vm = modelo()
        abrir(vm, prepararMedios = true, obtenerDetalle = soloConRed(cuenta()))
        runCurrent()

        assertNull(vm.preparacionDeMesa.value.intento)
        val espera = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, espera.paso)
        assertEquals("El cobro fue rechazado. No se cobró la tarjeta.", espera.aviso)
        assertNull(vm.estadoDeLaCuenta.value)
    }

    // hz:52819893:D6 #2 (Codex D3 r2 #1): cuenta de $1,000; A abona $600 en efectivo y B registra $600 con TARJETA. A recibe el 409 y la
    // app muere entre borrar su apartado y limpiar el intento. Al reabrir, la tarjeta de B coincidía por importe y A se quedaba en
    // «Falta confirmar el pago anterior» sin poder cobrar los $400. Una tarjeta no puede ser el efectivo de A.
    @Test fun `D6 un efectivo rechazado no se confunde con la tarjeta de otra caja del mismo importe`() = runTest {
        simularDiscoDePreparacion()
        val conFila = PreparacionDeMesa().agregar(60_000, FormaPreparadaDeMesa.Efectivo(60_000))!!
        val numero = conFila.pagos.single().numero
        val trabada = conFila.copy(
            numerosAutorizados = listOf(numero),
            saldoBaseEsperadoCents = 100_000,
            intento = com.avoqado.pos.payment.domain.IntentoDePagoPreparado(numero, "k-rechazada-409", 60_000, 0, 100_000, operadorId = "staff-1"),
        )
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", null, trabada, 0L))
        val vm = modelo()
        abrir(vm, prepararMedios = true, detalle = cuenta(total = 100_000, pagado = 60_000, falta = 40_000,
            pagos = listOf(abono("p-tarjeta-b", 60_000).copy(method = "CREDIT_CARD"))))
        runCurrent()

        assertNull(vm.preparacionDeMesa.value.intento)
        assertTrue(vm.state.value.toString(), vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        assertEquals(40_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertEquals("El pago anterior no se registró. Revisa la cuenta antes de cobrar.", vm.avisoPagoMixto.value)
    }

    // hz:52819893:D6 #3 (Codex D3 r2 #2+#3): un método del negocio (un vale que abre el cajón) recibe el 400 «ya está pagada». Su apartado
    // no se borra (pudo entrar por otro lado), pero se retiene con su motivo: «Sí se cobró» y el barrido ya no lo mandan sobre la cuenta
    // pagada. La SQL la prueba `CuentaYaPagadaSqlTest`.
    @Test fun `D6 un metodo del negocio rechazado por ya esta pagada se retiene con su motivo`() = runTest {
        simularDiscoDePreparacion()
        val vale = TenderTypeOption("vale", 1, "Vale", false, "OTHER", false, "MORE", 0, opensCashDrawer = true)
        val vm = modelo(tiposDePago = listOf(vale))
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Otro(ManualPaymentChoice.Tender(vale)))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            publicarSaldoTrasCobro(100_000, 0, listOf(abono("p-otra-caja", 100_000)))
            Result.failure(OrderRepository.ServerException(400, "Order is already paid"))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        val llave = reservas.keys.single()
        coVerify(exactly = 1) {
            dao.descartarPorCuentaYaPagada(llave, com.avoqado.pos.payment.data.ConciliacionDelCobro.CUENTA_YA_PAGADA, any())
        }
        coVerify(exactly = 0) { dao.descartarReservaRechazada(llave) }
        coVerify(exactly = 0) { impresora.openCashDrawer(any()) }
    }

    /** D6: el GET de la cuenta contesta sólo con red, como en el aparato (sin red la relectura falla y la mesa queda en «Reintentar»). */
    private fun soloConRed(detalle: OrderDetail): suspend () -> Result<OrderDetail> =
        { if (servidor.value) Result.success(detalle) else Result.failure(IOException("sin red")) }

    private fun preparacionConIntento(llave: String): PreparacionDeMesa {
        val conFila = PreparacionDeMesa().agregar(100_000, FormaPreparadaDeMesa.Efectivo(150_000))!!
        val numero = conFila.pagos.single().numero
        return conFila.copy(
            numerosAutorizados = listOf(numero),
            saldoBaseEsperadoCents = 100_000,
            intento = com.avoqado.pos.payment.domain.IntentoDePagoPreparado(numero, llave, 100_000, 0, 100_000, operadorId = "staff-1"),
        )
    }

    // hz:52819893:D3: el cuerpo del `/pay` lleva lo que faltaba sólo en vivo (lo ya recibido nunca se rechaza) y el 409 trae su código.
    @Test fun `D3 el pay lleva lo que faltaba solo en vivo y el 409 trae su codigo`() = kotlinx.coroutines.runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer().apply {
            repeat(2) {
                enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(409).setHeader("Content-Type", "application/json")
                    .setBody("""{"message":"La cuenta cambió mientras se cobraba","code":"ORDER_BALANCE_CHANGED"}"""))
            }
            start()
        }
        try {
            val client = okhttp3.OkHttpClient.Builder().addInterceptor { c ->
                c.proceed(c.request().newBuilder().url(server.url(c.request().url.encodedPath)).build())
            }.build()
            val repo = OrderRepository(storage, client, dao)

            val enVivo = repo.recordCashPayment("orden-1", 10_000, "staff-1", idempotencyKey = "k-vivo", capturedVenueId = "venue-1",
                expectedRemainingCents = 10_000)
            val cuerpo = server.takeRequest().body.readUtf8()
            assertTrue(cuerpo, "\"expectedRemainingCents\":10000" in cuerpo)
            assertEquals("ORDER_BALANCE_CHANGED", (enVivo.exceptionOrNull() as OrderRepository.ServerException).codigo)

            repo.recordCashPayment("orden-1", 10_000, "staff-1", idempotencyKey = "k-previa", capturedVenueId = "venue-1",
                capturaPrevia = true, expectedRemainingCents = 10_000)
            val previa = server.takeRequest().body.readUtf8()
            assertFalse(previa, "expectedRemainingCents" in previa)
        } finally {
            server.shutdown()
        }
    }

    private fun simularDiscoDePreparacion() {
        val porCuenta = mutableMapOf<Pair<String, String>, PreparacionDeMesa>()
        every { storage.leerPreparacionDeMesa(any(), any()) } answers {
            porCuenta[firstArg<String>() to secondArg<String>()]
        }
        every { storage.guardarPreparacionDeMesa(any(), any(), any(), any(), any()) } answers {
            val cuenta = firstArg<String>() to secondArg<String>()
            val version = arg<Long?>(2)
            if (porCuenta[cuenta]?.revision != version) false
            else {
                porCuenta[cuenta] = arg<PreparacionDeMesa>(3).copy(revision = (version ?: 0L) + 1)
                true
            }
        }
        every { storage.retirarPreparacionDeMesa(any(), any(), any()) } answers {
            val cuenta = firstArg<String>() to secondArg<String>()
            if (porCuenta[cuenta]?.revision != arg<Long>(2)) false
            else porCuenta.remove(cuenta) != null
        }
    }

    @Test fun `P1 preparar el efectivo final de una mesa deja el dinero intacto`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000))
        runCurrent()

        vm.elegirEfectivoMixto(60_000)
        vm.confirmCashCustom(70_000)
        runCurrent()

        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        coVerify(exactly = 0) { impresora.openCashDrawer(any()) }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        assertEquals(60_000, vm.estadoDeLaCuenta.value?.faltaCents)
    }

    @Test fun `P1 elegir terminal para el saldo final no envia dinero`() = runTest {
        coEvery { terminal.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal("terminal-1", "Barra")))
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000))
        runCurrent()

        vm.selectPaymentMethod(PaymentMethod.CARD, 60_000)
        runCurrent()
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()

        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        val ultima = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals(60_000, ultima.montoCents)
        assertEquals("Tarjeta", ultima.etiqueta)
        assertEquals("Barra", ultima.nombreTerminal)
        vm.cambiarUltimoPago(ultima)
        vm.finalizarUltimoPago(ultima)
        runCurrent()
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
    }

    @Test fun `P1 elegir un metodo configurado para el saldo final no registra dinero`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000))
        runCurrent()
        val vale = TenderTypeOption("vale", 1, "Vale", false, "OTHER", false, "MORE", 0)

        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale), 60_000)
        runCurrent()

        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals(60_000, vm.estadoDeLaCuenta.value?.faltaCents)
        val ultima = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals("Vale", ultima.etiqueta)
        assertNull(ultima.recibidoCents)
        coEvery {
            ordenes.recordCashPayment("orden-1", 60_000, "staff-1", 0, "CUSTOMAMOUNT", any(), null, vale,
                "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        } returns Result.success(OrderRepository.CashPayResult("p-vale", null, recordedAmountCents = 60_000))
        publicarSaldoTrasCobro(100_000, 0, listOf(abono("p-vale", 60_000).copy(method = "OTHER")))
        vm.finalizarUltimoPago(ultima)
        runCurrent()

        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 60_000, "staff-1", 0, "CUSTOMAMOUNT", any(), null, vale,
                "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 transferencia final en Windows no se registra si cae la red al esperar al disco`() = runTest {
        val lectura = LecturaDeLaMaquina()
        val vm = modelo(maquinaDeEfectivo = lectura.maquina)
        val previo = abono("previo", 20_000)
        abrir(vm, semilla = 10_000, detalle = cuenta(total = 30_000, pagado = 20_000, falta = 10_000, pagos = listOf(previo)),
            continuacion = true)
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } returns
            Result.failure(IOException("sin respuesta"))

        try {
            lectura.pausar(tras = 1)
            vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER), 10_000)
            runCurrent()
            assertEquals(10_000, vm.ultimoPagoDeMesa?.montoCents)
            assertFalse(lectura.empezo)
            assertTrue(reservas.isEmpty())
            servidor.value = false
            runCurrent()
            lectura.continuar()
            runCurrent()

            coVerify(exactly = 0) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
            assertTrue(reservas.isEmpty())
            assertEquals(10_000, vm.estadoDeLaCuenta.value?.faltaCents)
        } finally {
            lectura.continuar()
            runCurrent()
        }
    }

    @Test fun `R3 una transferencia en revision pierde red y otro toque no registra el saldo`() = runTest {
        val vm = modelo()
        val abonoPrevio = abono("p-abono", 5_000)
        val pendiente = cuenta(10_000, 5_000, 5_000, pagos = listOf(abonoPrevio))
        abrir(vm, semilla = 10_000, detalle = cuenta(total = 10_000, falta = 10_000))
        runCurrent()
        coEvery {
            ordenes.recordCashPayment("orden-1", 5_000, any(), any(), any(), any(), null, null, any(), any(), any(), any(), any(), expectedRemainingCents = any())
        } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-abono", null, recordedAmountCents = 5_000))
        }
        publicarSaldoTrasCobro(5_000, 5_000, listOf(abonoPrevio))
        vm.elegirEfectivoExactoMixto(5_000)
        runCurrent()
        assertEquals(5_000, vm.consumeCompletion()?.remainingBalanceCents)

        abrir(vm, semilla = 5_000, detalle = pendiente, continuacion = true, apertura = "reingreso")
        runCurrent()
        val transferencia = ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER)
        vm.confirmManualChoice(transferencia, 5_000)
        runCurrent()
        val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
        val reservasPrevias = reservas.toMap()
        coEvery {
            ordenes.recordCashPayment("orden-1", 5_000, any(), any(), any(), any(), ManualPaymentMethod.TRANSFER, null,
                any(), any(), any(), any(), any(), expectedRemainingCents = any())
        } returns Result.failure(IOException("sin conexión"))

        servidor.value = false
        runCurrent()
        vm.confirmManualChoice(transferencia)
        runCurrent()

        coVerify(exactly = 0) {
            ordenes.recordCashPayment("orden-1", 5_000, any(), any(), any(), any(), ManualPaymentMethod.TRANSFER, null,
                any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals(reservasPrevias, reservas)
        assertEquals(5_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertTrue(vm.ultimoPagoDeMesa === ultimo)

        vm.cambiarUltimoPago(ultimo)
        vm.confirmManualChoice(transferencia, 5_000)
        runCurrent()
        val nuevo = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals(5_000, nuevo.montoCents)
        assertEquals(reservasPrevias, reservas)
        vm.finalizarUltimoPago(nuevo)
        vm.finalizarUltimoPago(nuevo)
        runCurrent()

        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        assertEquals(5_000, reservas.values.single { it.syncStatus == "PENDING" }.amountCents)
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 5_000, any(), any(), any(), any(), ManualPaymentMethod.TRANSFER, null,
                any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 salir de terminal sin red conserva la parte editable sin cambiar la deuda real`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(10_000)
        coEvery { terminal.fetchOnlineTerminals(any()) } returns TerminalListResult.Error("sin red", sinRed = true)
        vm.selectPaymentMethod(PaymentMethod.CARD, 30_000)
        servidor.value = false
        runCurrent()
        val selector = vm.state.value as PaymentFlowState.SelectingTerminal
        assertEquals(30_000, selector.totalAmount)
        assertTrue(selector.sinLista != null)

        vm.cancelarVenta()
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(30_000), vm.state.value)
        assertEquals(100_000, vm.estadoDeLaCuenta.value?.faltaCents)
        servidor.value = true
        runCurrent()

        assertEquals(PaymentFlowState.SelectingPaymentMethod(30_000), vm.state.value)
        assertEquals(100_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertEquals(10_000, vm.buildPaymentContext().tipCents)
        assertEquals(RepartoDeParte.Ok(20_000, 10_000, 0), vm.repartoDeParte.value)
        assertFalse(vm.debeSalir.value)
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }

        coEvery {
            ordenes.recordCashPayment("orden-1", 20_000, "staff-1", 10_000, "CUSTOMAMOUNT", any(),
                ManualPaymentMethod.CARD_EXTERNAL, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-externo", null, recordedAmountCents = 20_000, recordedTipCents = 10_000))
        }
        publicarSaldoTrasCobro(30_000, 80_000, listOf(abono("p-externo", 20_000).copy(method = "OTHER", tipAmount = 100.0)), propina = 10_000)
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.CARD_EXTERNAL), 30_000)
        runCurrent()

        assertNull(vm.ultimoPagoDeMesa)
        assertEquals(80_000, vm.consumeCompletion()?.remainingBalanceCents)
    }

    @Test fun `R3 un billete para abonar se descarta con aviso si cae la red antes de confirmar`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 10_000, detalle = cuenta(total = 10_000, falta = 10_000))
        runCurrent()
        vm.elegirEfectivoMixto(5_000)
        runCurrent()
        assertTrue(vm.recepcionMixtaPreparada())
        assertFalse(vm.recepcionMixtaEsUltima())

        servidor.value = false
        vm.confirmCashCustom(6_000)
        runCurrent()

        assertEquals(PaymentFlowState.SelectingPaymentMethod(5_000), vm.state.value)
        assertEquals(10_000, vm.estadoDeLaCuenta.value?.faltaCents)
        assertEquals(PaymentFlowViewModel.ABONO_SIN_CONEXION, vm.avisoPagoMixto.value)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }

        vm.elegirEfectivoExactoMixto(10_000)
        runCurrent()
        assertEquals(10_000, vm.ultimoPagoDeMesa?.montoCents)
        assertTrue(reservas.isEmpty())
    }

    @Test fun `P1 Esc no puede salir mientras el efectivo final espera la revision de maquina`() = runTest {
        val lectura = LecturaDeLaMaquina()
        val vm = modelo(maquinaDeEfectivo = lectura.maquina)
        abrir(vm)
        runCurrent()
        vm.elegirEfectivoExactoMixto(100_000)
        runCurrent()
        val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-final", null, recordedAmountCents = 100_000))
        }
        publicarSaldoTrasCobro(100_000, 0, listOf(abono("p-final", 100_000)))

        try {
            lectura.pausar()
            vm.finalizarUltimoPago(ultimo)
            runCurrent()
            assertTrue(lectura.empezo)
            assertTrue(reservas.isEmpty())
            val aplicando = vm.state.value
            vm.cancelarVenta()
            vm.salirDejandoPendiente()
            lectura.continuar()
            runCurrent()

            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
            assertTrue((aplicando as? PaymentFlowState.Processing)?.efectivoEnVuelo == true)
            assertTrue((aplicando as PaymentFlowState.Processing).ultimoPagoDeMesa === ultimo)
            assertFalse(vm.debeSalir.value)
            assertEquals("p-final", (vm.state.value as? PaymentFlowState.Success)?.paymentId)
        } finally {
            lectura.continuar()
            runCurrent()
        }
    }

    @Test fun `P1 el saldo que cambio mientras se revisa la maquina vence el efectivo final`() = runTest {
        val lectura = LecturaDeLaMaquina()
        val vm = modelo(maquinaDeEfectivo = lectura.maquina)
        abrir(vm)
        runCurrent()
        vm.elegirEfectivoExactoMixto(100_000)
        runCurrent()
        val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } returns
            Result.failure(IOException("sin respuesta"))

        try {
            lectura.pausar()
            vm.finalizarUltimoPago(ultimo)
            runCurrent()
            assertTrue(lectura.empezo)
            sesion.updateRemaining(60_000)
            publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("otra-caja", 40_000)))
            lectura.continuar()
            runCurrent()

            coVerify(exactly = 0) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
            assertTrue(reservas.isEmpty())
            assertNull(vm.ultimoPagoDeMesa)
            assertEquals(60_000, vm.estadoDeLaCuenta.value?.faltaCents)
        } finally {
            lectura.continuar()
            runCurrent()
        }
    }

    @Test fun `P1 un candado de maquina al finalizar vuelve a la revision sin reservar`() = runTest {
        val lectura = LecturaDeLaMaquina()
        val vm = modelo(maquinaDeEfectivo = lectura.maquina)
        abrir(vm)
        runCurrent()
        vm.elegirEfectivoExactoMixto(100_000)
        runCurrent()
        val ultimo = requireNotNull(vm.ultimoPagoDeMesa)

        lectura.pausar()
        vm.finalizarUltimoPago(ultimo)
        runCurrent()
        lectura.continuar(bloqueada = true)
        runCurrent()

        assertTrue(vm.ultimoPagoDeMesa === ultimo)
        assertTrue(reservas.isEmpty())
        assertEquals(com.avoqado.pos.maquina.TEXTO_VENTA_EN_DUDA, vm.avisoPagoMixto.value)
        vm.cambiarUltimoPago(ultimo)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
    }

    @Test fun `R3 el efectivo exacto espera otro saldo si cambia durante la primera lectura de maquina`() = runTest {
        comprobarEleccionConSaldoNuevo { it.elegirEfectivoExactoMixto(5_000) }
    }

    @Test fun `R3 otro metodo espera otro saldo si cambia durante la primera lectura de maquina`() = runTest {
        comprobarEleccionConSaldoNuevo {
            it.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER), 5_000)
        }
    }

    private fun TestScope.comprobarEleccionConSaldoNuevo(elegir: (PaymentFlowViewModel) -> Unit) {
        val disco = LecturaDeLaMaquina()
        val vm = modelo(maquinaDeEfectivo = disco.maquina)
        val abonoPrevio = abono("p-abono", 5_000)
        abrir(vm, semilla = 5_000, continuacion = true, detalle = cuenta(10_000, 5_000, 5_000, pagos = listOf(abonoPrevio)))
        runCurrent()

        try {
            disco.pausar()
            elegir(vm)
            runCurrent()
            assertTrue(disco.empezo)
            sesion.updateRemaining(4_000)
            publicarSaldoTrasCobro(6_000, 4_000, listOf(abonoPrevio, abono("otra-caja", 1_000)))
            disco.continuar()
            runCurrent()

            assertNull(vm.ultimoPagoDeMesa)
            assertEquals(4_000, vm.estadoDeLaCuenta.value?.faltaCents)
            assertEquals(PaymentFlowState.SelectingPaymentMethod(4_000), vm.state.value)
            assertTrue(reservas.isEmpty())
        } finally {
            disco.continuar()
            runCurrent()
        }
    }

    @Test fun `P1 un abono exacto permanece exacto aunque el saldo final se redondee`() = runTest {
        val vm = modelo()
        every { ajustes.cashRoundingMode } returns MutableStateFlow(com.avoqado.pos.payment.domain.ModoDeRedondeo.DOWN)
        abrir(vm, semilla = 6_008, detalle = cuenta(total = 6_008, falta = 6_008))
        runCurrent()
        coEvery {
            ordenes.recordCashPayment("orden-1", 6_000, "staff-1", 0, "CUSTOMAMOUNT", any(), null, null,
                "venue-1", any(), any(), any(), any(), 0, null, expectedRemainingCents = any())
        } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null, recordedAmountCents = 6_000))
        }
        publicarSaldoTrasCobro(6_000, 8, listOf(abono("p-cash", 6_000)))

        vm.elegirEfectivoExactoMixto(6_000)
        runCurrent()

        assertNull(vm.ultimoPagoDeMesa)
        assertEquals(8, vm.consumeCompletion()?.remainingBalanceCents)
    }

    @Test fun `P1 terminal final solo recibe el saldo y la propina despues de Finalizar`() = runTest {
        coEvery { terminal.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal("terminal-1", "Barra")))
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000))
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(4_000)
        vm.selectPaymentMethod(PaymentMethod.CARD, 64_000)
        runCurrent()
        vm.selectTerminalAndPay("terminal-1")
        val ultima = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals(64_000, ultima.montoCents)
        coEvery { terminal.sendPaymentToTerminal("terminal-1", 60_000, 4_000, any(), "orden-1", any(), any(), any(), any(), 60_000) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")

        vm.finalizarUltimoPago(ultima)
        vm.finalizarUltimoPago(ultima)
        runCurrent()
        vm.volverAMetodosTrasRechazoMixto()

        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 60_000, 4_000, any(), "orden-1", any(), any(), any(), any(), 60_000)
        }
        assertEquals(PaymentFlowState.SelectingPaymentMethod(64_000), vm.state.value)
        assertNull(vm.ultimoPagoDeMesa)
        assertEquals(60_000, vm.estadoDeLaCuenta.value?.faltaCents)
    }

    @Test fun `P1 una segunda terminal no sustituye la confirmada mientras se lee la caja`() = runTest {
        coEvery { terminal.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal("terminal-1", "Barra"), OnlineTerminal("terminal-2", "Caja")))
        val leyoCaja = CompletableDeferred<Unit>()
        val devolverCaja = CompletableDeferred<Unit>()
        coEvery { cajas.getOpenSession() } coAnswers {
            leyoCaja.complete(Unit)
            devolverCaja.await()
            null
        }
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        val vm = modelo()
        abrir(vm)
        runCurrent()
        vm.selectPaymentMethod(PaymentMethod.CARD, 100_000)
        runCurrent()
        vm.selectTerminalAndPay("terminal-1")
        val ultima = requireNotNull(vm.ultimoPagoDeMesa)

        try {
            vm.finalizarUltimoPago(ultima)
            runCurrent()
            assertTrue(leyoCaja.isCompleted)
            assertTrue(vm.state.value is PaymentFlowState.Processing)

            vm.selectTerminalAndPay("terminal-2")
            vm.cancelarVenta()
            devolverCaja.complete(Unit)
            runCurrent()

            coVerify(exactly = 1) {
                terminal.sendPaymentToTerminal("terminal-1", 100_000, 0, any(), "orden-1", any(), any(), any(), any(), 100_000)
            }
            coVerify(exactly = 0) {
                terminal.sendPaymentToTerminal("terminal-2", any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
        } finally {
            devolverCaja.complete(Unit)
            runCurrent()
        }
    }

    @Test fun `P1 una propuesta de tarjeta pierde vigencia si se cae el servidor`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        vm.selectPaymentMethod(PaymentMethod.CARD, 100_000)
        vm.selectTerminalAndPay("terminal-1")
        val ultima = requireNotNull(vm.ultimoPagoDeMesa)

        servidor.value = false
        vm.finalizarUltimoPago(ultima)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertTrue(reservas.isEmpty())

        servidor.value = true
        runCurrent()
        vm.finalizarUltimoPago(ultima)
        runCurrent()
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P1 Finalizar no usa otra terminal cuando se desconecta la elegida`() = runTest {
        val a = OnlineTerminal("terminal-1", "Barra")
        val b = OnlineTerminal("terminal-2", "Caja")
        var lista = listOf(a, b)
        coEvery { terminal.fetchOnlineTerminals(any()) } answers { TerminalListResult.Success(lista) }
        val vm = modelo()
        abrir(vm)
        runCurrent()
        vm.selectPaymentMethod(PaymentMethod.CARD, 100_000)
        runCurrent()
        vm.selectTerminalAndPay(a.terminalId)
        val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
        assertTrue(vm.terminalDelUltimoPagoDisponible(ultimo, lista))

        lista = listOf(b)
        vm.finalizarUltimoPago(ultimo)
        runCurrent()
        assertEquals(listOf(b), vm.onlineTerminals.value)
        assertTrue(vm.ultimoPagoDeMesa === ultimo)
        assertFalse(vm.terminalDelUltimoPagoDisponible(ultimo, vm.onlineTerminals.value))
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        vm.cambiarUltimoPago(ultimo)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
    }

    @Test fun `P1 Esc y Cambiar despues de Finalizar no interrumpen la comprobacion de terminal`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        vm.selectPaymentMethod(PaymentMethod.CARD, 100_000)
        runCurrent()
        vm.selectTerminalAndPay("terminal-1")
        val tarjeta = requireNotNull(vm.ultimoPagoDeMesa)
        val respondio = CompletableDeferred<TerminalListResult>()
        val consultando = CompletableDeferred<Unit>()
        coEvery { terminal.fetchOnlineTerminals(any()) } coAnswers {
            consultando.complete(Unit)
            respondio.await()
        }
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")

        try {
            vm.finalizarUltimoPago(tarjeta)
            vm.finalizarUltimoPago(tarjeta)
            runCurrent()
            assertTrue(consultando.isCompleted)
            assertTrue((vm.state.value as? PaymentFlowState.Processing)?.ultimoPagoDeMesa === tarjeta)
            vm.cambiarUltimoPago(tarjeta)
            vm.cancelarVenta()
            vm.elegirEfectivoExactoMixto(100_000)
            assertNull(vm.ultimoPagoDeMesa)
            coVerify(exactly = 0) {
                terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
            respondio.complete(TerminalListResult.Success(listOf(OnlineTerminal("terminal-1", "Barra"))))
            runCurrent()

            assertFalse(vm.debeSalir.value)
            assertTrue(reservas.isEmpty())
            coVerify(exactly = 1) {
                terminal.sendPaymentToTerminal("terminal-1", any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
        } finally {
            respondio.complete(TerminalListResult.Error("limpiar prueba"))
            runCurrent()
        }
    }

    @Test fun `R3 Esc no cancela el ultimo pago enviado al lector`() = runTest {
        val vm = modelo()
        val solicitud = "solicitud-final"
        val entregarLlave = seguirLlavesDeTerminal()
        val respuesta = CompletableDeferred<TerminalPaymentResult>()
        every { terminal.intentoEnVuelo() } returns IntentoDeCobroEnVuelo(solicitud, "terminal-1", "venue-1")
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 100_000, 0)
        every { cancelacion.registrar(any()) } returns true
        every { cancelacion.estado(solicitud) } returns MutableStateFlow(null)
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            entregarLlave(solicitud)
            respuesta.await()
        }
        abrir(vm)
        runCurrent()
        vm.selectPaymentMethod(PaymentMethod.CARD, 100_000)
        runCurrent()
        vm.selectTerminalAndPay("terminal-1")

        try {
            val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
            vm.finalizarUltimoPago(ultimo)
            runCurrent()
            val enLector = vm.state.value as PaymentFlowState.SentToTerminal
            assertTrue(enLector.ultimoPagoDeMesa === ultimo)
            vm.cancelarVenta()
            runCurrent()
            verify(exactly = 0) { cancelacion.registrar(any()) }
            assertTrue(vm.state.value is PaymentFlowState.SentToTerminal)
            assertFalse(vm.debeSalir.value)
            vm.cancelarUltimoEnTerminal(enLector)
            runCurrent()

            verify(exactly = 1) { cancelacion.registrar(match {
                it.requestId == solicitud && it.terminalId == "terminal-1" && it.orderId == "orden-1"
            }) }
            assertTrue(vm.state.value is PaymentFlowState.CancelandoCobro)
        } finally {
            respuesta.complete(TerminalPaymentResult.Undetermined("Sin respuesta", solicitud))
            runCurrent()
        }
    }

    @Test fun `R4 el motivo del rechazo del ultimo pago se mantiene con la cuenta hasta reconocerlo`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 5_000, detalle = cuenta(total = 5_000, falta = 5_000))
        runCurrent()
        val mensaje = "La terminal rechazó la tarjeta"
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error(mensaje, requestId = "solicitud-rechazada")

        vm.selectPaymentMethod(PaymentMethod.CARD, 5_000)
        runCurrent()
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        vm.volverAMetodosTrasRechazoMixto()
        runCurrent()

        assertEquals(5_000, vm.estadoDeLaCuenta.value?.faltaCents)
        val conRechazo = vm.state.value as PaymentFlowState.SelectingPaymentMethod
        assertEquals(mensaje, conRechazo.rechazoDefinitivoUltimoPago)
        assertNull(vm.avisoPagoMixto.value)
        vm.descartarAvisoPagoMixto()
        advanceTimeBy(2_601)
        runCurrent()
        assertTrue(vm.state.value === conRechazo)
        vm.reconocerRechazoDefinitivoDelUltimoPago(conRechazo)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(5_000), vm.state.value)
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertTrue(reservas.isEmpty())
    }

    @Test fun `R4 perder la red no muestra rechazo hasta confirmar el folio del ultimo lector`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val solicitud = "solicitud-final"
        val entregarLlave = seguirLlavesDeTerminal()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            entregarLlave(solicitud)
            TerminalPaymentResult.Undetermined("Sin respuesta", solicitud, sinRed = true)
        }
        vm.selectPaymentMethod(PaymentMethod.CARD, 100_000)
        runCurrent()
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        assertTrue(vm.state.value is PaymentFlowState.Undetermined)
        assertNull(vm.avisoPagoMixto.value)

        coEvery { terminal.resolveOutcome(solicitud, any(), any()) } returns
            TerminalPaymentResult.Error("Tarjeta declinada", requestId = solicitud)
        vm.recheckCardCharge()
        runCurrent()
        vm.volverAMetodosTrasRechazoMixto()
        runCurrent()

        assertEquals("Tarjeta declinada", (vm.state.value as? PaymentFlowState.SelectingPaymentMethod)?.rechazoDefinitivoUltimoPago)
        assertEquals(100_000, vm.estadoDeLaCuenta.value?.faltaCents)
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P1 un error en la lectura de terminal mantiene el borrador y permite reintentar`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        vm.selectPaymentMethod(PaymentMethod.CARD, 100_000)
        runCurrent()
        vm.selectTerminalAndPay("terminal-1")
        val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
        coEvery { terminal.fetchOnlineTerminals(any()) } returns TerminalListResult.Error("timeout")
        vm.finalizarUltimoPago(ultimo)
        runCurrent()

        assertTrue(vm.ultimoPagoDeMesa === ultimo)
        assertTrue(vm.avisoPagoMixto.value.orEmpty().contains("reintentar"))
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }

        coEvery { terminal.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal("terminal-1", "Barra")))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.finalizarUltimoPago(ultimo)
        runCurrent()

        assertNull(vm.ultimoPagoDeMesa)
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P1 finalizar efectivo usa el recibido y redondeo mostrados una sola vez`() = runTest {
        val vm = modelo()
        every { ajustes.cashRoundingMode } returns MutableStateFlow(com.avoqado.pos.payment.domain.ModoDeRedondeo.UP)
        abrir(vm, semilla = 10_008, detalle = cuenta(total = 10_008, falta = 10_008))
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(1_000)
        vm.elegirEfectivoMixto(11_008)
        vm.confirmCashCustom(12_000)
        val ultima = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals(11_008, ultima.montoCents)
        assertEquals(12_000, ultima.recibidoCents)
        assertEquals(950, ultima.cambioCents)
        assertEquals(42, ultima.redondeoCents)
        assertTrue(reservas.isEmpty())

        val pago = abono("p-final", 10_008).copy(tipAmount = 10.0)
        val bloqueo = CompletableDeferred<Unit>()
        coEvery {
            ordenes.recordCashPayment("orden-1", 10_008, "staff-1", 1_000, "CUSTOMAMOUNT", any(), null, null,
                "venue-1", any(), any(), any(), any(), 42, "UP", expectedRemainingCents = any())
        } coAnswers {
            bloqueo.await()
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-final", null, recordedAmountCents = 10_008,
                recordedTipCents = 1_000, cashRetainedCents = 11_050, cashRoundingCents = 42))
        }
        publicarSaldoTrasCobro(11_008, 0, listOf(pago), propina = 1_000)

        try {
            vm.finalizarUltimoPago(ultima)
            vm.finalizarUltimoPago(ultima)
            runCurrent()
            val reserva = reservas.values.single()
            assertEquals(12_000, reserva.cashTenderedCents)
            assertEquals(950, reserva.changeCents)
            assertNull(vm.ultimoPagoDeMesa)
        } finally {
            bloqueo.complete(Unit)
            runCurrent()
        }
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 el saldo local que cambio invalida el ultimo pago de la mesa`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000))
        runCurrent()
        vm.elegirEfectivoExactoMixto(60_000)
        val ultima = requireNotNull(vm.ultimoPagoDeMesa)

        sesion.updateRemaining(50_000)
        publicarSaldoTrasCobro(50_000, 50_000, listOf(abono("otro", 50_000)))
        vm.finalizarUltimoPago(ultima)
        runCurrent()

        assertTrue(reservas.isEmpty())
        assertNull(vm.ultimoPagoDeMesa)
        assertEquals(50_000, vm.estadoDeLaCuenta.value?.faltaCents)
    }

    @Test fun `P1 ultimo pago anterior no afecta otra apertura de la misma mesa`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "anterior")
        runCurrent()
        vm.elegirEfectivoExactoMixto(100_000)
        val anterior = requireNotNull(vm.ultimoPagoDeMesa)

        abrir(vm, apertura = "nueva")
        runCurrent()
        vm.elegirEfectivoExactoMixto(100_000)
        val nueva = requireNotNull(vm.ultimoPagoDeMesa)
        vm.finalizarUltimoPago(anterior)
        vm.cambiarUltimoPago(anterior)
        runCurrent()

        assertTrue(reservas.isEmpty())
        assertTrue(vm.ultimoPagoDeMesa === nueva)
    }

    @Test fun `P1 si se cae la red durante la recepcion el efectivo total espera Finalizar y usa su cola`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(total = 60_000, falta = 60_000))
        runCurrent()
        vm.elegirEfectivoMixto(60_000)
        servidor.value = false
        runCurrent()
        vm.confirmCashCustom(70_000)

        val ultima = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals(10_000, ultima.cambioCents)
        assertTrue(reservas.isEmpty())
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            assertEquals("EN_VUELO", reservas.getValue(arg(5)).syncStatus)
            Result.failure(IOException("sin respuesta"))
        }
        vm.finalizarUltimoPago(ultima)
        runCurrent()

        val reserva = reservas.values.single()
        assertEquals("PENDING", reserva.syncStatus)
        assertEquals("FULLPAYMENT", reserva.splitType)
        assertEquals(60_000, reserva.amountCents)
        assertEquals(70_000, reserva.cashTenderedCents)
        assertTrue((vm.state.value as PaymentFlowState.Success).isQueued)
    }

    @Test fun `P1 el ultimo billete tras otro abono espera Finalizar si la red cae al recibirlo`() = runTest {
        val vm = modelo()
        val previo = abono("previo", 20_000)
        abrir(vm, semilla = 10_000, detalle = cuenta(total = 30_000, pagado = 20_000, falta = 10_000, pagos = listOf(previo)),
            continuacion = true)
        runCurrent()
        vm.elegirEfectivoMixto(10_000)
        servidor.value = false
        runCurrent()
        vm.confirmCashCustom(12_000)
        runCurrent()

        val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals(2_000, ultimo.cambioCents)
        assertEquals(listOf("previo"), vm.estadoDeLaCuenta.value?.pagos?.map { it.paymentId })
        cobrarUnaVezSinRespuesta(vm, ultimo)
        assertEquals(10_000, reservas.values.single().amountCents)
        assertEquals(12_000, reservas.values.single().cashTenderedCents)
    }

    @Test fun `P1 F5 elegido en Windows conserva la revision si se corta la red mientras espera al disco`() = runTest {
        val lectura = LecturaDeLaMaquina()
        val vm = modelo(maquinaDeEfectivo = lectura.maquina)
        abrir(vm, semilla = 10_000, detalle = cuenta(total = 10_000, falta = 10_000))
        runCurrent()
        try {
            lectura.pausar()
            vm.elegirEfectivoExactoMixto(10_000)
            runCurrent()
            assertTrue(lectura.empezo)
            servidor.value = false
            runCurrent()
            lectura.continuar()
            runCurrent()

            val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
            assertEquals(10_000, ultimo.recibidoCents)
            cobrarUnaVezSinRespuesta(vm, ultimo)
            assertEquals(10_000, reservas.values.single().cashTenderedCents)
        } finally {
            lectura.continuar()
            runCurrent()
        }
    }

    private fun TestScope.cobrarUnaVezSinRespuesta(vm: PaymentFlowViewModel, ultimo: com.avoqado.pos.payment.domain.UltimoPagoDeMesa) {
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } returns
            Result.failure(IOException("sin respuesta"))
        vm.finalizarUltimoPago(ultimo)
        vm.finalizarUltimoPago(ultimo)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 la recepcion tras quitar propina conserva el abono como parcial`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 10_000, detalle = cuenta(total = 10_000, falta = 10_000))
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(2_000)
        vm.elegirEfectivoMixto(1_000)
        vm.quitarPropina()

        assertTrue(vm.recepcionMixtaPreparada())
        assertFalse(vm.recepcionMixtaEsUltima())
        assertEquals(PaymentFlowState.CollectingCashAmount(1_000), vm.state.value)
        coEvery {
            ordenes.recordCashPayment("orden-1", 1_000, "staff-1", 0, "CUSTOMAMOUNT", any(), null, null,
                "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-abono", null, recordedAmountCents = 1_000))
        }
        publicarSaldoTrasCobro(1_000, 9_000, listOf(abono("p-abono", 1_000)))
        vm.confirmCashCustom(2_000)
        runCurrent()

        assertNull(vm.ultimoPagoDeMesa)
        assertEquals(listOf(1_000), vm.cambiosDeMesa.value.map { it.cents })
        assertEquals(9_000, vm.consumeCompletion()?.remainingBalanceCents)
    }

    @Test fun `P1 exacto con importe mayor al nuevo saldo tras quitar propina propone el saldo ajustado`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 2_500, detalle = cuenta(total = 2_500, falta = 2_500))
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(3_000)
        vm.elegirEfectivoExactoMixto(2_700)
        assertEquals(3_000, vm.avisoDePropina.value?.propinaCents)
        vm.quitarPropina()
        runCurrent()

        val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals(2_500, ultimo.montoCents)
        assertEquals(2_500, ultimo.recibidoCents)
        assertEquals(0, ultimo.cambioCents)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 al cerrar el proceso antes de Finalizar no queda pago por recuperar`() = runTest {
        val anterior = modelo()
        abrir(anterior, apertura = "antes", semilla = 5_000, detalle = cuenta(total = 5_000, falta = 5_000))
        runCurrent()
        anterior.elegirEfectivoExactoMixto(5_000)
        val ultimo = requireNotNull(anterior.ultimoPagoDeMesa)
        servidor.value = false
        runCurrent()
        assertTrue(anterior.ultimoPagoDeMesa === ultimo)
        assertTrue(reservas.isEmpty())

        almacen.clear()
        val reabierto = modelo()
        abrir(reabierto, apertura = "sin-red", semilla = 5_000)
        runCurrent()

        assertNull(reabierto.ultimoPagoDeMesa)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(5_000), reabierto.state.value)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 si otra caja abono el cambio final usa lo que el servidor retuvo`() = runTest {
        val vm = modelo()
        every { ajustes.cashRoundingMode } returns MutableStateFlow(com.avoqado.pos.payment.domain.ModoDeRedondeo.UP)
        abrir(vm, semilla = 30_008, detalle = cuenta(total = 30_008, falta = 30_008))
        runCurrent()
        vm.elegirEfectivoMixto(30_008)
        vm.confirmCashCustom(40_000)
        val ultima = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals(9_950, ultima.cambioCents)

        coEvery {
            ordenes.recordCashPayment("orden-1", 30_008, "staff-1", 0, "CUSTOMAMOUNT", any(), null, null,
                "venue-1", any(), any(), any(), any(), 42, "UP", expectedRemainingCents = any())
        } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null, recordedAmountCents = 25_000,
                cashRetainedCents = 25_000, cashRoundingCents = 0))
        }
        publicarSaldoTrasCobro(30_008, 0, listOf(abono("otra-caja", 5_008), abono("p-cash", 25_000)))
        vm.finalizarUltimoPago(ultima)
        runCurrent()

        val exito = vm.state.value as PaymentFlowState.Success
        assertEquals(25_000, exito.totalAmount)
        assertEquals(15_000, exito.changeAmount)
        assertEquals(0, exito.roundingCents)
        assertEquals(0, vm.consumeCompletion()?.remainingBalanceCents)
    }

    @Test fun `R5 la consulta fallida del ultimo pago en efectivo muestra el cambio registrado`() = runTest {
        val vm = modelo()
        every { ajustes.cashRoundingMode } returns MutableStateFlow(com.avoqado.pos.payment.domain.ModoDeRedondeo.UP)
        abrir(vm, semilla = 30_008, detalle = cuenta(total = 30_008, falta = 30_008))
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(1_000)
        vm.elegirEfectivoMixto(31_008)
        vm.confirmCashCustom(40_000)
        val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals(8_950, ultimo.cambioCents)
        coEvery {
            ordenes.recordCashPayment("orden-1", 30_008, any(), 1_000, "CUSTOMAMOUNT", any(), null, null,
                any(), any(), any(), any(), any(), 42, "UP", expectedRemainingCents = any())
        } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult(
                paymentId = "p-confirmado", receiptAccessKey = null, receiptUrl = "https://recibos.example/prueba",
                remainingBalanceCents = 0, orderPaymentStatus = "PAID",
                recordedAmountCents = 24_700, recordedTipCents = 300, cashRetainedCents = 25_000, cashRoundingCents = 0,
            ))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.failure(IOException("sin respuesta"))

        vm.finalizarUltimoPago(ultimo)
        runCurrent()
        val lectura = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, lectura.paso)
        val registrado = requireNotNull(lectura.ultimoPagoDeMesa)
        assertEquals(15_000, registrado.cambioCents)
        assertEquals(25_000, registrado.montoCents)
        assertEquals(40_000, registrado.recibidoCents)
        assertEquals(0, registrado.redondeoCents)
        assertEquals(300, registrado.propinaRegistradaCents)
        assertEquals("https://recibos.example/prueba", registrado.urlDelReciboDelPago)
        assertNull(vm.consumeCompletion())
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 cien de efectivo con veinte de propina abona ochenta sin preparar el final`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 10_000, detalle = cuenta(total = 10_000, falta = 10_000))
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(2_000)
        coEvery {
            ordenes.recordCashPayment("orden-1", 8_000, "staff-1", 2_000, "CUSTOMAMOUNT", any(), null, null,
                "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-abono", null, recordedAmountCents = 8_000, recordedTipCents = 2_000))
        }
        publicarSaldoTrasCobro(10_000, 2_000, listOf(abono("p-abono", 8_000).copy(tipAmount = 20.0)), propina = 2_000)

        vm.elegirEfectivoExactoMixto(10_000)
        runCurrent()

        assertNull(vm.ultimoPagoDeMesa)
        assertEquals(2_000, vm.consumeCompletion()?.remainingBalanceCents)
    }

    @Test fun `P1 el efectivo final confirmado usa su cuenta aunque se abra otra mientras carga la caja`() = runTest {
        val leyoCaja = CompletableDeferred<Unit>()
        val devolverCaja = CompletableDeferred<Unit>()
        coEvery { cajas.getOpenSession() } coAnswers {
            leyoCaja.complete(Unit)
            devolverCaja.await()
            null
        }
        coEvery {
            ordenes.recordCashPayment("orden-1", 10_000, "staff-1", 0, "CUSTOMAMOUNT", any(), null, null,
                "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-a", null, recordedAmountCents = 10_000))
        }
        val vm = modelo()
        abrir(vm, apertura = "A", semilla = 10_000, detalle = cuenta(total = 10_000, falta = 10_000))
        runCurrent()
        vm.elegirEfectivoMixto(10_000)
        vm.confirmCashCustom(12_000)
        val pagoA = requireNotNull(vm.ultimoPagoDeMesa)

        try {
            vm.finalizarUltimoPago(pagoA)
            runCurrent()
            assertTrue(leyoCaja.isCompleted)
            assertTrue(reservas.isEmpty())

            abrir(vm, apertura = "B", semilla = 15_000, orderId = "orden-2", detalle = cuenta(total = 15_000, falta = 15_000))
            runCurrent()
            vm.elegirEfectivoExactoMixto(15_000)
            val pagoB = requireNotNull(vm.ultimoPagoDeMesa)
            devolverCaja.complete(Unit)
            runCurrent()

            val reserva = reservas.values.single()
            assertEquals("orden-1", reserva.orderId)
            assertEquals(12_000, reserva.cashTenderedCents)
            assertEquals(2_000, reserva.changeCents)
            assertTrue(vm.ultimoPagoDeMesa === pagoB)
            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
        } finally {
            devolverCaja.complete(Unit)
            runCurrent()
        }
    }


    @Test fun `P1 efectivo intermedio pulsa el cajon una vez y no imprime recibo`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val caja = SavedPrinter(id = "caja", name = "Caja", connectionType = "internal", address = "internal")
        every { impresora.getDefaultPrinter(PrinterRole.RECEIPT) } returns caja
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null))
        }
        publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("p-cash", 40_000)))

        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        vm.confirmCashPreset(40_000)
        runCurrent()

        coVerify(exactly = 1) { impresora.openCashDrawer(caja) }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
    }

    @Test fun `P1 una impresion en curso bloquea duplicados y publica el resultado al continuar la misma mesa`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "parte-impresion")
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.failure(IOException("sin respuesta"))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = "p-card", receiptAccessKey = "acceso-tarjeta")
        val primerEnvio = CompletableDeferred<Unit>()
        val primeraRespuesta = CompletableDeferred<Unit>()
        coEvery { terminal.printReceiptOnTerminal("terminal-1", any(), "p-card", "acceso-tarjeta") } coAnswers {
            primerEnvio.complete(Unit)
            primeraRespuesta.await()
            Result.success(Unit)
        }

        try {
            vm.selectPaymentMethod(PaymentMethod.CARD, 40_000)
            vm.selectTerminalAndPay("terminal-1")
            runCurrent()
            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
            vm.imprimirComprobanteDeTarjeta("p-card")
            runCurrent()
            assertTrue(primerEnvio.isCompleted)

            val conAbono = publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("p-card", 40_000).copy(method = "CREDIT_CARD")))
            vm.retry()
            runCurrent()
            assertEquals(60_000, vm.consumeCompletion()?.remainingBalanceCents)
            abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "parte-siguiente", continuacion = true)
            runCurrent()

            assertTrue("El envío sigue en curso después de avanzar", vm.printSending.value)
            vm.imprimirComprobanteDeTarjeta("p-card")
            runCurrent()
            coVerify(exactly = 1) { terminal.printReceiptOnTerminal("terminal-1", any(), "p-card", "acceso-tarjeta") }
            primeraRespuesta.complete(Unit)
            runCurrent()
            assertFalse(vm.printSending.value)
            assertEquals("Ticket impreso en la terminal", vm.printResult.value)

            val otraRespuesta = CompletableDeferred<Unit>()
            coEvery { terminal.printReceiptOnTerminal("terminal-1", any(), "p-card", "acceso-tarjeta") } coAnswers {
                otraRespuesta.await()
                Result.failure(IOException("falló la impresión anterior"))
            }
            try {
                vm.imprimirComprobanteDeTarjeta("p-card")
                runCurrent()
                assertTrue(vm.printSending.value)
                abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "otra-sesion")
                runCurrent()
                otraRespuesta.complete(Unit)
                runCurrent()
                assertFalse(vm.printSending.value)
                assertNull(vm.printResult.value)
            } finally {
                otraRespuesta.complete(Unit)
                runCurrent()
            }
        } finally {
            primeraRespuesta.complete(Unit)
            runCurrent()
        }
        coVerify(exactly = 1) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 una impresion aceptada antes de avanzar se envia aunque cambie la apertura antes de despacharla`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "parte-impresion")
        runCurrent()
        val conAbono = publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("p-card", 40_000).copy(method = "CREDIT_CARD")))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = "p-card", receiptAccessKey = "acceso-tarjeta")
        coEvery { terminal.printReceiptOnTerminal("terminal-1", any(), "p-card", "acceso-tarjeta") } returns Result.success(Unit)
        vm.selectPaymentMethod(PaymentMethod.CARD, 40_000)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        assertEquals(60_000, vm.consumeCompletion()?.remainingBalanceCents)

        vm.imprimirComprobanteDeTarjeta("p-card")
        assertTrue(vm.printSending.value)
        abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "parte-siguiente", continuacion = true)
        runCurrent()

        coVerify(exactly = 1) { terminal.printReceiptOnTerminal("terminal-1", any(), "p-card", "acceso-tarjeta") }
        assertFalse(vm.printSending.value)
        assertEquals("Ticket impreso en la terminal", vm.printResult.value)
    }

    @Test fun `P1 la tarjeta aprobada permite imprimir aunque falle la lectura y salir revoca la accion`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "lectura-fallida")
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.failure(IOException("sin respuesta"))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = "p-card", receiptAccessKey = "acceso-tarjeta", cardLastFour = "5293")
        coEvery { terminal.printReceiptOnTerminal("terminal-1", any(), "p-card", "acceso-tarjeta") } returns Result.success(Unit)
        vm.selectPaymentMethod(PaymentMethod.CARD, 40_000)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        assertTrue(vm.estadoDeLaCuenta.value?.pagos.isNullOrEmpty())

        vm.imprimirComprobanteDeTarjeta("p-card")
        runCurrent()
        coVerify(exactly = 1) { terminal.printReceiptOnTerminal("terminal-1", any(), "p-card", "acceso-tarjeta") }

        vm.salirDeLaLecturaMixta()
        vm.imprimirComprobanteDeTarjeta("p-card")
        runCurrent()
        coVerify(exactly = 1) { terminal.printReceiptOnTerminal(any(), any(), any(), any()) }
        coVerify(exactly = 1) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 el cambio confirmado sigue en el selector hasta acuse pero no reaparece al reabrir`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "primera-parte")
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null, recordedAmountCents = 40_000))
        }
        val conAbono = publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("p-cash", 40_000)))
        vm.elegirEfectivoMixto(40_000)
        vm.confirmCashCustom(50_000)
        runCurrent()
        val cambio = vm.cambiosDeMesa.value.single()
        assertEquals(10_000, cambio.cents)
        assertEquals(60_000, vm.consumeCompletion()?.remainingBalanceCents)

        abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "segunda-parte", continuacion = true)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        assertEquals(listOf(cambio), vm.cambiosDeMesa.value)
        vm.entenderCambiosDeMesa(listOf(cambio))
        assertTrue(vm.cambiosDeMesa.value.isEmpty())

        abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "otra-sesion")
        runCurrent()
        assertTrue(vm.cambiosDeMesa.value.isEmpty())
        coVerify(exactly = 1) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
    }

    // hz:52819893:D4 (Codex v5 r5 #6): el cajero sale al PLANO sin tocar «Listo»; el plano destruye la pantalla y su ViewModel.
    @Test fun `D4 el cambio pendiente sobrevive a que el plano destruya la pantalla y vuelve en la misma mesa`() = runTest {
        val avisos = AvisosDeCambioDeMesa()
        val vm = modelo(avisosDeCambio = avisos)
        abrir(vm, apertura = "primera-parte")
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null, recordedAmountCents = 40_000))
        }
        val conAbono = publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("p-cash", 40_000)))
        vm.elegirEfectivoMixto(40_000)
        vm.confirmCashCustom(50_000)
        runCurrent()
        val cambio = vm.cambiosDeMesa.value.single()
        assertEquals(10_000, cambio.cents)

        // Otra mesa, en una pantalla nueva (la de antes se destruye): no ve el cambio de la primera.
        val otraMesa = modelo(avisosDeCambio = avisos)
        abrir(otraMesa, orderId = "orden-2", apertura = "otra-mesa")
        runCurrent()
        assertTrue(otraMesa.cambiosDeMesa.value.isEmpty())

        // De vuelta a la primera mesa, otra pantalla nueva: el aviso sigue hasta «Listo».
        val deVuelta = modelo(avisosDeCambio = avisos)
        abrir(deVuelta, semilla = 60_000, detalle = conAbono, apertura = "de-vuelta")
        runCurrent()
        assertEquals(listOf(cambio), deVuelta.cambiosDeMesa.value)
        deVuelta.entenderCambiosDeMesa(listOf(cambio))
        assertTrue(deVuelta.cambiosDeMesa.value.isEmpty())

        val trasListo = modelo(avisosDeCambio = avisos)
        abrir(trasListo, semilla = 60_000, detalle = conAbono, apertura = "tras-listo")
        runCurrent()
        assertTrue(trasListo.cambiosDeMesa.value.isEmpty())
        coVerify(exactly = 1) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
    }

    // hz:52819893:D4 (Codex d3-d4 #6): A registra $400 con $500 y, sin tocar «Listo», registra el siguiente abono. Empezar ese registro no
    // borra los $100 por entregar: si el abono nuevo falla, el aviso sigue (aquí y tras el plano). Sólo «Listo» lo quita.
    @Test fun `D4 el siguiente abono no borra el cambio pendiente aunque falle`() = runTest {
        simularDiscoDePreparacion()
        val avisos = AvisosDeCambioDeMesa()
        val vm = modelo(avisosDeCambio = avisos)
        abrir(vm, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(40_000, FormaPreparadaDeMesa.Efectivo(50_000))
        vm.prepararPagoDeMesa(60_000, FormaPreparadaDeMesa.Efectivo(100_000))
        val primero = abono("p-1", 40_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            publicarSaldoTrasCobro(40_000, 60_000, listOf(primero))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
        }
        val foto = vm.preparacionDeMesa.value
        vm.registrarPreparadosDeMesa(foto, numeroDeAbono = foto.pagos.first().numero)
        runCurrent()
        assertEquals(listOf(10_000), vm.cambiosDeMesa.value.map { it.cents })
        val completado = requireNotNull(vm.consumeCompletion())
        val conAbono = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(primero))
        abrir(vm, prepararMedios = true, semilla = completado.remainingBalanceCents, continuacion = true, detalle = conAbono)
        runCurrent()
        assertEquals(listOf(60_000), vm.preparacionDeMesa.value.pagos.map { it.montoCents })

        val otraCaja = abono("p-otra-caja", 20_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            publicarSaldoTrasCobro(60_000, 40_000, listOf(primero, otraCaja))
            Result.failure(OrderRepository.ServerException(409,
                "La cuenta M-1 cambió mientras se cobraba: otra caja abonó y ahora falta \$400.00. No se registró este efectivo.",
                codigo = "ORDER_BALANCE_CHANGED"))
        }
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        coVerify(exactly = 2) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
        assertEquals(listOf(10_000), vm.cambiosDeMesa.value.map { it.cents })
        val trasElPlano = modelo(avisosDeCambio = avisos)
        abrir(trasElPlano, semilla = 40_000, detalle = cuenta(pagado = 60_000, falta = 40_000, pagos = listOf(primero, otraCaja)),
            apertura = "tras-el-plano")
        runCurrent()
        assertEquals(listOf(10_000), trasElPlano.cambiosDeMesa.value.map { it.cents })
    }

    @Test fun `D4 un cambio de hace mas de 12 h ya no sale al volver a la mesa`() = runTest {
        var ahora = 1_000_000L
        val avisos = AvisosDeCambioDeMesa { ahora }
        val vm = modelo(avisosDeCambio = avisos)
        abrir(vm, apertura = "primera-parte")
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null, recordedAmountCents = 40_000))
        }
        val conAbono = publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("p-cash", 40_000)))
        vm.elegirEfectivoMixto(40_000)
        vm.confirmCashCustom(50_000)
        runCurrent()
        assertEquals(listOf(10_000), vm.cambiosDeMesa.value.map { it.cents })

        ahora += AvisosDeCambioDeMesa.VIGENCIA_MS
        val deVuelta = modelo(avisosDeCambio = avisos)
        abrir(deVuelta, semilla = 60_000, detalle = conAbono, apertura = "al-dia-siguiente")
        runCurrent()
        assertTrue(deVuelta.cambiosDeMesa.value.isEmpty())
    }

    @Test fun `B el cambio sigue a la vista tras Reintentar hasta que el cajero toca Listo`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "primera-parte")
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null, recordedAmountCents = 40_000))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.failure(IOException("sin respuesta"))
        vm.elegirEfectivoMixto(40_000)
        vm.confirmCashCustom(50_000)
        runCurrent()
        val lectura = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, lectura.paso)
        assertEquals(10_000, lectura.cambioCents)

        assertEquals(listOf(10_000), vm.cambiosDeMesa.value.map { it.cents })
        // Codex v5 r3 («un solo aviso»): reintentar la lectura ni lo borra ni lo duplica; sólo «Listo» lo quita.
        publicarSaldoTrasCobro(40_000, 60_000, listOf(abono("p-cash", 40_000)))
        vm.retry()
        runCurrent()
        assertEquals(listOf(10_000), vm.cambiosDeMesa.value.map { it.cents })
        vm.entenderCambiosDeMesa(vm.cambiosDeMesa.value)
        assertTrue(vm.cambiosDeMesa.value.isEmpty())
        coVerify(exactly = 1) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
    }

    @Test fun `B un efectivo en cola anota su cambio al abrir el cajon y la sincronizacion no lo repite`() = runTest {
        val estadoCola = MutableStateFlow<String?>("PENDING")
        every { dao.observarEstado(any()) } returns estadoCola
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000))
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            servidor.value = false
            Result.failure(IOException("se perdió la respuesta del pago"))
        }
        vm.elegirEfectivoMixto(60_000)
        vm.confirmCashCustom(100_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        // El cajón se abrió con el efectivo en cola: el aviso ya dice cuánto entregar.
        assertEquals(listOf(40_000 to 100_000), vm.cambiosDeMesa.value.map { it.cents to it.recibidoCents })

        val fila = reservas.values.single()
        reservas[fila.id] = fila.copy(syncStatus = "SYNCED")
        publicarSaldoTrasCobro(100_000, 0, listOf(abono("p-cola", 60_000)))
        servidor.value = true
        estadoCola.value = "SYNCED"
        runCurrent()
        // La sincronización no agrega otro: sigue siendo el mismo aviso hasta «Listo».
        assertEquals(listOf(40_000), vm.cambiosDeMesa.value.map { it.cents })
    }

    @Test fun `P1 al reabrir se restaura el recibido del abono confirmado en esta caja y el ticket queda completo`() = runTest {
        val captura = com.avoqado.pos.payment.data.CapturaDelCobro(
            venueId = "venue-1", key = "captura-anterior", orderId = "orden-1", amountCents = 45_000,
            tipCents = 0, splitType = "CUSTOMAMOUNT", method = "CASH", tenderTypeId = null,
            tenderRevision = null, cashTenderedCents = 50_000, changeCents = 5_000, customerId = null,
        )
        val fila = PendingPaymentEntity(
            id = captura.key, venueId = captura.venueId, staffId = "staff-1", amountCents = 45_000,
            tipCents = 0, method = "CASH", paymentType = "ORDER", orderId = "orden-1", capturedOrderRef = "orden-1",
            cashTenderedCents = 50_000, changeCents = 5_000, syncStatus = "SYNCED",
            q15CaptureJson = com.avoqado.pos.payment.data.ConciliacionDelCobro.guardarCaptura(captura),
            q15ResultJson = """{"paymentId":"p-historico","orderId":"orden-1","amountCents":40000}""",
        )
        coEvery { dao.efectivoConfirmadoParaRecibo("venue-1", "orden-1", "") } returns listOf(fila)
        val anterior = abono("p-historico", 40_000)
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(anterior)))
        runCurrent()
        assertTrue(vm.cambiosDeMesa.value.isEmpty())
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(
            cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(anterior, abono("p-cash", 60_000))),
        )
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null, recordedAmountCents = 60_000))
        }
        val impreso = slot<ReceiptData>()
        coEvery { impresora.autoPrintReceipt(capture(impreso)) } returns Unit
        vm.confirmCashPreset(60_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        val pago = requireNotNull(impreso.captured.pagos).single { it.montoCents == 40_000 }
        assertEquals(50_000, pago.recibidoCents)
        assertEquals(10_000, pago.cambioCents)
        coVerify(exactly = 1) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
    }

    /** hz:0e9fdf20:D1, visto en la tablet: el papel de la mesa decía «Efectivo $500.00 · Ajustes $300.00» y no que ya había pagado en línea. */
    @Test fun `P1 el ticket de la mesa nombra el anticipo pagado en linea y sus pagos suman el total`() = runTest {
        val conAnticipo = cuenta(total = 80_000, pagado = 30_000, falta = 50_000).copy(pagadoEnLineaCents = 30_000)
        val vm = modelo()
        abrir(vm, semilla = 50_000, detalle = conAnticipo)
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(
            cuenta(total = 80_000, pagado = 80_000, falta = 0, estado = "PAID", pagos = listOf(abono("p-cash", 50_000))).copy(pagadoEnLineaCents = 30_000),
        )
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null, recordedAmountCents = 50_000))
        }
        val impreso = slot<ReceiptData>()
        coEvery { impresora.autoPrintReceipt(capture(impreso)) } returns Unit
        vm.confirmCashPreset(50_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        assertEquals(listOf("Pagado en línea" to 30_000, "Efectivo" to 50_000), impreso.captured.pagos?.map { it.etiqueta to it.montoCents })
        assertEquals(80_000, impreso.captured.total)
        // Sólo se pinta: lo que decide quién cobró sigue viendo un solo pago.
        assertEquals(listOf("p-cash"), vm.estadoDeLaCuenta.value?.pagos?.map { it.paymentId })
    }

    @Test fun `P1 la evidencia local no disponible deja cobrar el saldo de la lectura`() = runTest {
        coEvery { dao.efectivoConfirmadoParaRecibo("venue-1", "orden-1", "") } throws IllegalStateException("lectura local no disponible")
        val anterior = abono("p-historico", 40_000)
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(anterior)))
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        assertEquals(listOf("p-historico"), vm.estadoDeLaCuenta.value?.pagos?.map { it.paymentId })
        assertTrue(vm.cambiosDeMesa.value.isEmpty())
    }

    @Test fun `P1 tarjeta y efectivo producen papel conjunto y conservan el comprobante de la tarjeta`() = runTest {
        val vm = modelo()
        val pCard = abono("p-card", 40_000).copy(method = "CREDIT_CARD")
        val pEfectivo = abono("p-cash", 60_000)
        abrir(vm, apertura = "parte-1")
        runCurrent()
        val conAbono = publicarSaldoTrasCobro(40_000, 60_000, listOf(pCard))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Success(
                paymentId = "p-card", cardLastFour = "5293",
                receiptAccessKey = "acceso-tarjeta", receiptUrl = "https://example.test/tarjeta",
            )
        val parteImpresa = slot<ReceiptData>()
        coEvery { terminal.printReceiptOnTerminal("terminal-1", capture(parteImpresa), "p-card", "acceso-tarjeta") } returns
            Result.success(Unit)
        val finalImpreso = slot<ReceiptData>()
        coEvery { impresora.autoPrintReceipt(capture(finalImpreso)) } returns Unit

        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, false))
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()

        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        assertEquals(60_000, vm.consumeCompletion()?.remainingBalanceCents)
        abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "parte-2", continuacion = true)
        runCurrent()
        vm.imprimirComprobanteDeTarjeta("p-card")
        runCurrent()
        coVerify(exactly = 1) { terminal.printReceiptOnTerminal("terminal-1", any(), "p-card", "acceso-tarjeta") }

        val saldada = cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(pCard, pEfectivo)).copy(
            subtotal = 950.00, discountAmount = 30.00, serviceChargeAmount = 50.00, addedTaxAmount = 30.00,
        )
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(saldada)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", "acceso-efectivo", "https://example.test/efectivo",
                remainingBalanceCents = 0, orderPaymentStatus = "PAID", recordedAmountCents = 60_000))
        }
        assertEquals(RepartoDeParte.Ok(60_000, 0, 0), vm.fijarMontoDeLaParte(60_000, true, true))
        vm.confirmCashPreset(100_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
        val r = finalImpreso.captured
        assertEquals(100_000, r.total)
        assertEquals(95_000, r.subtotal)
        assertEquals(3_000, r.discountAmount)
        assertEquals(5_000, r.serviceChargeAmount)
        assertEquals(3_000, r.taxAmount)
        assertNull(r.cashTendered)
        assertNull(r.changeAmount)
        val pagos = requireNotNull(r.pagos)
        assertEquals(listOf(40_000, 60_000), pagos.map { it.montoCents })
        assertNull(pagos[0].recibidoCents)
        assertEquals(100_000, pagos[1].recibidoCents)
        assertEquals(40_000, pagos[1].cambioCents)

        vm.imprimirComprobanteDeTarjeta("p-card")
        runCurrent()
        coVerify(exactly = 2) { terminal.printReceiptOnTerminal("terminal-1", any(), "p-card", "acceso-tarjeta") }
        coVerify(exactly = 2) { terminal.printReceiptOnTerminal(any(), any(), any(), any()) }
        assertEquals(40_000, parteImpresa.captured.total)
        assertEquals("5293", parteImpresa.captured.cardLastFour)
        assertEquals("https://example.test/tarjeta", parteImpresa.captured.receiptUrl)
        assertNull(parteImpresa.captured.pagos)

        assertEquals(listOf(40_000), vm.cambiosDeMesa.value.map { it.cents })
        // Codex v5 r4 #6: volver a abrir la MISMA cuenta conserva el aviso sin «Listo»; sólo «Listo» u otra cuenta lo quitan.
        abrir(vm, detalle = conAbono, apertura = "otra-sesion")
        runCurrent()
        assertEquals(listOf(40_000), vm.cambiosDeMesa.value.map { it.cents })
        vm.entenderCambiosDeMesa(vm.cambiosDeMesa.value)
        assertTrue(vm.cambiosDeMesa.value.isEmpty())
        assertEquals(listOf("p-card"), vm.estadoDeLaCuenta.value?.pagos?.map { it.paymentId })
        vm.imprimirComprobanteDeTarjeta("p-card")
        runCurrent()
        coVerify(exactly = 2) { terminal.printReceiptOnTerminal(any(), any(), any(), any()) }
    }

    @Test fun `P1 quitar propina abre monto recibido sin acreditar el billete`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null, recordedAmountCents = 5_000))
        }

        vm.elegirEfectivoMixto(5_000)
        runCurrent()
        val aviso = requireNotNull(vm.avisoDePropina.value)
        assertEquals("Este monto no cubre la propina", aviso.titulo)
        assertTrue(reservas.isEmpty())

        vm.quitarPropina(aviso)
        runCurrent()
        assertEquals(5_000, (vm.state.value as PaymentFlowState.CollectingCashAmount).total)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }

        publicarSaldoTrasCobro(5_000, 95_000, listOf(abono("p-cash", 5_000)))
        vm.confirmCashCustom(6_000)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 5_000, "staff-1", 0, "CUSTOMAMOUNT", any(),
                null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals(1_000, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).cambioCents)
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
    }

    private fun publicarSaldoTrasCobro(pagado: Int, falta: Int, pagos: List<OrderDetailPayment>, propina: Int = 0): OrderDetail =
        cuenta(total = pagado + falta, pagado = pagado, falta = falta, propina = propina,
            estado = if (falta == 0) "PAID" else "PARTIAL", pagos = pagos).also { detalle ->
            coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(detalle)
        }

    private fun abono(id: String, centavos: Int) =
        OrderDetailPayment(id = id, amount = centavos / 100.0, status = "COMPLETED", method = "CASH")

    private val colaDeMesas = mockk<com.avoqado.pos.core.data.sync.SyncOutbox>(relaxed = true)

    private fun modelo(
        pideRevision: Boolean = false,
        pidePropina: Boolean = false,
        maquinaDeEfectivo: MaquinaDeEfectivo? = null,
        cobroConSaldo: CobroConSaldoCoordinator? = null,
        cobrosLocalesDeSaldo: CobrosLocalesDeLaCuenta? = null,
        rolesDeSaldo: RoleManager? = null,
        avisosDeCambio: AvisosDeCambioDeMesa = AvisosDeCambioDeMesa(),
        tiposDePago: List<TenderTypeOption> = emptyList(),
    ): PaymentFlowViewModel {
        every { ajustes.cashRoundingMode } returns MutableStateFlow(null)
        every { ajustes.getCurrentSettings() } returns TpvSettings(
            showReviewScreen = pideRevision,
            showTipScreen = pidePropina,
        )
        return PaymentFlowViewModel(
            orderRepository = ordenes,
            cashPaymentRepository = efectivo,
            tenderTypeRepository = mockk<com.avoqado.pos.payment.data.TenderTypeRepository>(relaxed = true) {
                every { tenderTypes } returns MutableStateFlow(tiposDePago)
            },
            terminalPaymentService = terminal,
            tpvSettingsRepository = ajustes,
            paymentSyncService = mockk(relaxed = true),
            cashDrawerRepository = cajas,
            kdsRepository = mockk(relaxed = true),
            kdsOrderBus = mockk(relaxed = true),
            printerService = impresora,
            secureStorage = storage,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true),
            tableSession = sesion,
            syncOutbox = colaDeMesas,
            customerDisplay = CustomerDisplayState().also { pantallaDelCliente = it },
            areaTicketRepository = area,
            cancelacionDeCobro = cancelacion,
            savedStateHandle = SavedStateHandle(),
            connectivityMonitor = red,
            tableServiceRepository = mesas,
            maquinaDeEfectivo = maquinaDeEfectivo,
            cobroConSaldo = cobroConSaldo,
            cobrosLocalesDeSaldo = cobrosLocalesDeSaldo,
            rolesDeSaldo = rolesDeSaldo,
            avisosDeCambio = avisosDeCambio,
        ).also { almacen.put("cobro", it) }
    }

    @After fun cerrar() {
        almacen.clear()
        if (::pantallaDelCliente.isInitialized) pantallaDelCliente.idle()
    }

    private fun cuenta(
        total: Int = 100_000,
        pagado: Int = 0,
        falta: Int = 100_000,
        propina: Int = 0,
        estado: String = if (pagado > 0) "PARTIAL" else "PENDING",
        pagos: List<OrderDetailPayment> = emptyList(),
    ) = OrderDetail(
        id = "orden-1",
        status = "PENDING",
        paymentStatus = estado,
        preBillBalance = PreBillBalance(total, pagado, falta, propina),
        payments = pagos,
    )

    private fun abrir(
        modelo: PaymentFlowViewModel,
        semilla: Int = 100_000,
        detalle: OrderDetail = cuenta(),
        tipo: CartItemType = CartItemType.CustomAmount,
        split: String = "FULLPAYMENT",
        desdeMesa: Boolean = true,
        apertura: String? = null,
        continuacion: Boolean = false,
        cliente: String? = null,
        orderId: String = "orden-1",
        provisional: Boolean = false,
        cobroSinRed: Boolean = false,
        separacion: Boolean = false,
        prepararMedios: Boolean = false,
        versionVista: Int? = null,
        requiereLectura: Boolean = false,
        obtenerDetalle: suspend () -> Result<OrderDetail> = { Result.success(detalle.copy(id = orderId)) },
    ) {
        coEvery { mesas.getOrderDetail("venue-1", orderId) } coAnswers { obtenerDetalle() }
        sesion.start(TableSession.Active(
            tableId = if (orderId == "orden-1") "mesa-1" else "mesa-2",
            tableNumber = if (orderId == "orden-1") "1" else "2",
            areaName = null,
            orderId = orderId,
            orderNumber = "M-1",
            version = 1,
            totalCents = semilla,
            mode = TableSession.Mode.PAYING,
            isProvisional = provisional,
            cobroSinRed = cobroSinRed,
            versionVista = versionVista,
            requiereLecturaServidor = requiereLectura,
            cobroPorSeparacion = separacion,
        ))
        modelo.setSplitConfig(split, customAmountCents = if (split == "CUSTOMAMOUNT") 30_000 else null)
        modelo.startPaymentFlow(
            CartState(items = listOf(CartItem(type = tipo, name = "Cuenta Mesa 1", unitPrice = semilla))),
            customerId = cliente,
            apertura = apertura,
            habilitarPagoMixtoDeMesa = desdeMesa,
            continuacionDePagoMixto = continuacion,
            prepararMediosDeMesa = prepararMedios,
            mesa = modelo.mesaPorCobrar(),
        )
    }

    @Test fun `P1 una tarjeta heredada que se aprueba durante el GET no se reconoce con una foto anterior`() = runTest {
        val vm = modelo()
        val solicitud = "solicitud-heredada"
        val fotoTomada = CompletableDeferred<Unit>()
        val devolverFoto = CompletableDeferred<Unit>()
        var cobrado = false
        every { terminal.pendienteDeLaVenta("orden-1") } returns solicitud
        every { terminal.yaCobrado(solicitud) } answers { cobrado }
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 40_000, 0)
        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } returns ConsultaDeEstado(
            ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = "p-heredado", orderId = "orden-1"),
            sinRespuesta = false,
        )
        var lecturas = 0
        var fotoNueva: Result<OrderDetail> = Result.failure(IOException("respuesta perdida"))
        abrir(vm, obtenerDetalle = {
            lecturas++
            if (lecturas == 1) {
                val vieja = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-otro", 40_000)))
                fotoTomada.complete(Unit)
                devolverFoto.await()
                Result.success(vieja)
            } else fotoNueva
        })

        try {
            runCurrent()
            assertTrue(fotoTomada.isCompleted)
            cobrado = true
            devolverFoto.complete(Unit)
            runCurrent()

            assertNull(vm.estadoDeLaCuenta.value)
            assertFalse(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
            vm.confirmCashPreset(60_000)
            vm.selectPaymentMethod(PaymentMethod.CARD)
            runCurrent()
            assertEquals(2, lecturas)
            coVerify(exactly = 0) { terminal.reconocerCobro(solicitud) }
            coVerify(exactly = 0) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
            coVerify(exactly = 0) {
                terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }

            fotoNueva = Result.success(cuenta(pagado = 80_000, falta = 20_000, pagos = listOf(
                abono("p-otro", 40_000), abono("p-heredado", 40_000).copy(method = "CREDIT_CARD"),
            )))
            vm.retry()
            runCurrent()
            assertEquals(3, lecturas)
            assertEquals(PaymentFlowState.SelectingPaymentMethod(20_000), vm.state.value)
            assertEquals(listOf("p-otro", "p-heredado"), vm.estadoDeLaCuenta.value?.pagos?.map { it.paymentId })
            coVerify(exactly = 1) { terminal.reconocerCobro(solicitud) }
            coVerify(atLeast = 1) { terminal.consultarEstado(solicitud, "venue-1", any()) }
            assertNull(vm.consumeCompletion())
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        } finally {
            devolverFoto.complete(Unit)
            runCurrent()
        }
    }

    /** hz:f240839f:D18 (Codex r2 #2): la mesa se cerró recién abierto el cobro; la lectura se tiraba y se quedaba en «Leyendo la cuenta…». */
    @Test fun `D18 si la mesa se cierra mientras se lee la cuenta, el cobro lo dice y deja salir`() = runTest {
        val vm = modelo()
        abrir(vm, obtenerDetalle = {
            sesion.finalizar("venue-1", setOf("orden-1"))
            Result.success(cuenta(pagado = 0, falta = 100_000))
        })
        runCurrent()

        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
    }

    @Test fun `P1 la lectura de una tarjeta heredada sin identidad comprobable conserva su marca`() = runTest {
        val vm = modelo()
        val solicitud = "solicitud-heredada"
        every { terminal.pendienteDeLaVenta("orden-1") } returns solicitud
        every { terminal.yaCobrado(solicitud) } returns true
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 40_000, 0)
        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } returns ConsultaDeEstado(
            ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = "p-otro", orderId = "otra-orden"),
            sinRespuesta = false,
        )
        abrir(vm, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-otro", 40_000))))
        runCurrent()

        assertFalse(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        assertNull(vm.estadoDeLaCuenta.value)
        assertEquals("El cobro anterior sí se había realizado", vm.previousChargeResolved.value)
        vm.reconocerCobroAnteriorResuelto()
        coVerify(exactly = 0) { terminal.reconocerCobro(solicitud) }
    }

    @Test fun `P1 si cae el GET de la tarjeta heredada se queda en la cuenta y solo consulta de nuevo`() = runTest {
        val vm = modelo()
        val solicitud = "solicitud-heredada"
        val pago = abono("p-heredado", 40_000).copy(method = "CREDIT_CARD")
        every { terminal.pendienteDeLaVenta("orden-1") } returns solicitud
        every { terminal.yaCobrado(solicitud) } returns true
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 40_000, 0)
        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } returns
            ConsultaDeEstado(ChargeStatusProbe.Unreachable, sinRespuesta = true)
        abrir(vm, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(pago)))
        runCurrent()

        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        assertNull(vm.previousChargeResolved.value)
        assertNull(vm.estadoDeLaCuenta.value)
        coVerify(exactly = 0) { terminal.reconocerCobro(solicitud) }

        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } returns ConsultaDeEstado(
            ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = pago.id, orderId = "orden-1"),
            sinRespuesta = false,
        )
        vm.retry()
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        coVerify(exactly = 1) { terminal.reconocerCobro(solicitud) }
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 2) { terminal.consultarEstado(solicitud, "venue-1", any()) }
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 la tarjeta heredada en 404 o pendiente conserva la marca y deja reintentar solo GET`() = runTest {
        val vm = modelo()
        val solicitud = "solicitud-heredada"
        val pago = abono("p-heredado", 40_000).copy(method = "CREDIT_CARD")
        every { terminal.pendienteDeLaVenta("orden-1") } returns solicitud
        every { terminal.yaCobrado(solicitud) } returns true
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 40_000, 0)
        var probe: ChargeStatusProbe = ChargeStatusProbe.NotFound
        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } coAnswers {
            ConsultaDeEstado(probe, sinRespuesta = false)
        }

        abrir(vm, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(pago)))
        runCurrent()
        for (sinVeredicto in listOf(
            ChargeStatusProbe.Known("UNKNOWN", inProgress = false, orderId = "orden-1"),
            ChargeStatusProbe.Known("IN_PROGRESS", inProgress = true, orderId = "orden-1"),
            ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = pago.id, orderId = "orden-1"),
        )) {
            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
            assertNull(vm.previousChargeResolved.value)
            assertNull(vm.estadoDeLaCuenta.value)
            verify(exactly = 0) { terminal.reconocerCobro(solicitud) }
            probe = sinVeredicto
            vm.retry()
            runCurrent()
        }

        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        verify(exactly = 1) { terminal.reconocerCobro(solicitud) }
        coVerify(exactly = 4) { terminal.consultarEstado(solicitud, "venue-1", any()) }
        coVerify(exactly = 4) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 el efectivo total elegido tras perder red se revisa y conserva la cola y el recibo de siempre`() = runTest {
        comprobarRutaLegadaSinRed(cuenta())
    }

    @Test fun `P1 el efectivo total tras perder red se revisa aun con un abono historico`() = runTest {
        comprobarRutaLegadaSinRed(cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-de-otra-caja", 40_000))))
    }

    @Test fun `P1 el efectivo por total conserva la cola si cae red despues de elegir el importe`() = runTest {
        comprobarRutaLegadaSinRed(cuenta(), elegirTotalAntes = true)
    }

    @Test fun `P1 transferencia por todo conserva la cola si cae red despues de elegir el importe`() = runTest {
        comprobarRutaLegadaSinRed(cuenta(), elegirTotalAntes = true,
            forma = ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
    }

    @Test fun `P1 vale por el saldo completo confirma y conserva la cola si cae la red`() = runTest {
        val vale = TenderTypeOption("vale", 1, "Vale", false, "OTHER", false, "MORE", 0, opensCashDrawer = true)
        comprobarRutaLegadaSinRed(cuenta(), forma = ManualPaymentChoice.Tender(vale))
    }

    @Test fun `P1 una mesa abierta sin red puede guardar la transferencia total por la ruta anterior`() = runTest {
        comprobarRutaLegadaSinRed(cuenta(), forma = ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER), abrioSinRed = true)
    }

    private fun TestScope.comprobarRutaLegadaSinRed(
        detalle: OrderDetail,
        elegirTotalAntes: Boolean = false,
        forma: ManualPaymentChoice? = null,
        abrioSinRed: Boolean = false,
    ) {
        val vm = modelo()
        val saldo = requireNotNull(detalle.preBillBalance).remainingBalanceCents
        // Es una apertura normal de Pagar, sin continuación de una parte de este flujo.
        if (abrioSinRed) conectado.value = false
        abrir(vm, semilla = saldo, detalle = detalle)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(saldo), vm.state.value)
        if (elegirTotalAntes) {
            assertEquals(RepartoDeParte.Ok(saldo, 0, 0), vm.fijarMontoDeLaParte(saldo, true, forma == null))
        }
        coEvery {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        } returns Result.failure(IOException("sin conexión"))

        conectado.value = false
        val cambio = if (forma == null) 10_000 else 0
        if (forma == null) {
            vm.selectPaymentMethod(PaymentMethod.CASH)
            vm.confirmCashPreset(saldo + cambio)
        } else {
            vm.confirmManualChoice(forma)
        }
        runCurrent()

        if (!abrioSinRed) {
            val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
            assertTrue(reservas.isEmpty())
            vm.finalizarUltimoPago(ultimo)
            runCurrent()
        }
        val exito = vm.state.value as PaymentFlowState.Success
        assertTrue(exito.isQueued)
        assertEquals(cambio, exito.changeAmount)
        val reserva = reservas.values.single()
        assertEquals("PENDING", reserva.syncStatus)
        assertEquals("FULLPAYMENT", reserva.splitType)
        assertEquals("orden-1", reserva.orderId)
        val completion = requireNotNull(vm.consumeCompletion())
        assertEquals(reserva.id, completion.parteEnCola)
        assertNull(completion.saldoConfirmado)
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", saldo, "staff-1", 0, "FULLPAYMENT", reserva.id,
                (forma as? ManualPaymentChoice.Fixed)?.method, (forma as? ManualPaymentChoice.Tender)?.option,
                "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
        coVerify(exactly = if (abrioSinRed) 0 else 1) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
    }

    @Test fun `P1 reintentar efectivo con la reserva y la misma llave conserva la ruta legada inicial`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()

        val llaves = mutableListOf<String>()
        coEvery {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        } coAnswers {
            llaves += arg<String>(5)
            assertEquals("EN_VUELO", reservas.getValue(llaves.last()).syncStatus)
            if (llaves.size == 1) Result.failure(OrderRepository.ServerException(409, "Conflicto de la orden"))
            else Result.failure(IOException("sin respuesta"))
        }

        conectado.value = false
        vm.confirmCashPreset(110_000)
        runCurrent()
        assertTrue(reservas.isEmpty())
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        assertTrue(vm.state.value is PaymentFlowState.Error)
        assertEquals(1, llaves.size)
        assertEquals(llaves.single(), reservas.values.single().id)
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }

        conectado.value = true
        vm.retry()
        runCurrent()

        assertEquals(2, llaves.size)
        assertEquals(llaves.first(), llaves.last())
        assertEquals("PENDING", reservas.values.single().syncStatus)
        assertTrue((vm.state.value as PaymentFlowState.Success).isQueued)
        assertEquals(llaves.first(), vm.consumeCompletion()?.parteEnCola)
        coVerify(exactly = 2) {
            ordenes.recordCashPayment("orden-1", 100_000, "staff-1", 0, "FULLPAYMENT", llaves.first(), null, null,
                "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
        coVerify(exactly = 1) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
    }

    @Test fun `P1 la mesa cobra 400 con una reserva de 400 antes del pay`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val post = CompletableDeferred<Unit>()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            val reserva = reservas.getValue(arg<String>(5))
            assertEquals("EN_VUELO", reserva.syncStatus)
            assertEquals("orden-1", reserva.orderId)
            assertEquals(40_000, reserva.amountCents)
            assertEquals(0, reserva.tipCents)
            assertEquals("CUSTOMAMOUNT", reserva.splitType)
            post.await()
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }
        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        vm.confirmCashPreset(40_000)
        runCurrent()
        try {
            coVerify(exactly = 1) { mesas.getOrderDetail("venue-1", "orden-1") }
            coVerify(exactly = 1) {
                ordenes.recordCashPayment("orden-1", 40_000, "staff-1", 0, "CUSTOMAMOUNT",
                    reservas.values.single().id, null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
            }
        } finally { post.complete(Unit); runCurrent() }
    }

    @Test fun `P1 la tarjeta lleva la base de la parte la propina y el saldo completo de la lectura`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        assertEquals(RepartoDeParte.Ok(30_000, 10_000, 0), vm.fijarMontoDeLaParte(40_000, true, false))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 30_000, 10_000, null, "orden-1", "staff-1",
                any(), any(), null, 100_000)
        }
    }

    /** hz:736a17d8:D1 (Codex r2 #1): tras un abono la caja pasa al siguiente cobro sin enseñar estrellas; ahí pregunta la terminal. */
    @Test fun `la caja se encarga de la calificacion solo con el cobro que liquida la cuenta`() = runTest {
        suspend fun quienPregunta(parteCents: Int): Boolean? {
            val vm = modelo(pideRevision = true)
            with(pantallaDelCliente) { setPresenting(true); setCustomerCaptureEnabled(true); setTouchCapable(true) }
            abrir(vm)
            runCurrent()
            vm.fijarMontoDeLaParte(parteCents, true, false)
            val aviso = mutableListOf<Boolean?>()
            coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), posHandlesReview = captureNullable(aviso)) } returns
                TerminalPaymentResult.Error("La tarjeta fue rechazada")
            vm.selectPaymentMethod(PaymentMethod.CARD)
            vm.selectTerminalAndPay("terminal-1")
            vm.ultimoPagoDeMesa?.let { vm.finalizarUltimoPago(it) }
            runCurrent()
            return aviso.single()
        }
        assertNull(quienPregunta(40_000))
        assertEquals(true, quienPregunta(100_000))
    }

    @Test fun `P1 la ultima parte usa el importe leido aunque el carrito diga 50 centavos mas`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 60_050, detalle = cuenta(pagado = 40_000, falta = 60_000))
        runCurrent()
        assertEquals(RepartoDeParte.Ok(60_000, 0, 0), vm.fijarMontoDeLaParte(60_000, true, false))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 60_000, 0, null, "orden-1", "staff-1",
                any(), any(), null, 60_000)
        }
    }

    @Test fun `P1 tarjeta rechazada y despues preset de efectivo por todo cobran todo sin cambio`() = runTest {
        comprobarEfectivoTrasRechazo { confirmCashPreset(100_000) }
    }

    @Test fun `P1 tarjeta rechazada y despues efectivo tecleado por todo cobran todo sin cambio`() = runTest {
        comprobarEfectivoTrasRechazo { confirmCashCustom(100_000) }
    }

    private fun TestScope.comprobarEfectivoTrasRechazo(
        confirmar: PaymentFlowViewModel.() -> Unit,
    ) {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.fijarMontoDeLaParte(40_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        assertTrue(vm.state.value is PaymentFlowState.Error)
        vm.volverAMetodosTrasRechazoMixto()
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        servidor.value = false
        runCurrent()
        assertEquals("La tarjeta fue rechazada", vm.avisoPagoMixto.value)
        vm.descartarAvisoPagoMixto()
        runCurrent()
        assertEquals("Sin conexión: cobra el total con una sola forma de pago", vm.avisoPagoMixto.value)
        servidor.value = true
        runCurrent()
        assertNull(vm.avisoPagoMixto.value)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(abono("p-1", 100_000))))
        vm.confirmar()
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 100_000, "staff-1", 0, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals(0, (vm.state.value as PaymentFlowState.Success).changeAmount)
    }

    @Test fun `P1 elegir otra vez tarjeta tras rechazo usa un monto nuevo`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.fijarMontoDeLaParte(40_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()

        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-2")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-2", 100_000, 0, null, "orden-1", "staff-1",
                any(), any(), null, 100_000)
        }
    }

    @Test fun `P1 reintentar la tarjeta en duda conserva la llave y el monto de la misma parte`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val duda = TerminalPaymentResult.Undetermined("Sin respuesta", "solicitud-1")
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns duda
        coEvery { terminal.resolveOutcome("solicitud-1", any(), any()) } returns duda
        vm.fijarMontoDeLaParte(40_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()

        vm.confirmCashPreset(100_000)
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
        assertTrue(vm.state.value is PaymentFlowState.Undetermined)
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }

        vm.recheckCardCharge()
        runCurrent()
        assertEquals(40_000, (vm.state.value as PaymentFlowState.Undetermined).totalAmount)
        vm.cerrarEntradaDePagoMixto()
        vm.retry()
        runCurrent()
        assertEquals(40_000, (vm.state.value as PaymentFlowState.Undetermined).totalAmount)
        coVerify(exactly = 2) { terminal.resolveOutcome("solicitud-1", false, false) }
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 40_000, 0, null, "orden-1", "staff-1",
                any(), any(), null, 100_000)
        }
    }

    @Test fun `P1 teclear efectivo recibido no aumenta la parte en efectivo que se eligio`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-1", 40_000))))
        vm.fijarMontoDeLaParte(40_000, true, true)
        vm.confirmCashCustom(100_000)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 40_000, "staff-1", 0, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals(60_000, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).cambioCents)
    }

    @Test fun `P1 la cuenta que cambio relee lo que falta y no reintenta cobrar`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 40_000, falta = 60_000))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La cuenta cambió", requestId = "solicitud-1",
                noSeCreo = true, cuentaCambio = true, remainingCents = 60_000)
        vm.fijarMontoDeLaParte(100_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        assertEquals(60_000, vm.estadoDeLaCuenta.value?.faltaCents)
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    // hz:2ff61ccf:D3: quien pagó $400 + $100 ya dejó su propina: el % de lo que sigue es de los $600 que faltan.
    @Test fun `P1 el porcentaje no suma otra vez la propina ya pagada`() = runTest {
        sesion.pagosDeLaMismaPersona = setOf("p-1")
        val vm = modelo(pideRevision = true, pidePropina = true)
        abrir(vm, semilla = 60_000, detalle = cuenta(total = 110_000, pagado = 50_000, falta = 60_000, propina = 10_000,
            pagos = listOf(abono("p-1", 40_000).copy(tipAmount = 100.0))))
        runCurrent()
        assertEquals(60_000, vm.currentTipPercentageBaseCents())
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
    }

    @Test fun `P1 la mesa liquidada por otra caja no ofrece volver a cobrar`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val mensaje = "La cuenta ya está pagada. Este cobro NO se envió."
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error(mensaje, requestId = "solicitud-1", noSeCreo = true, cuentaNoCobrable = true)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID"))

        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        assertEquals(0, vm.estadoDeLaCuenta.value?.faltaCents)
        val lectura = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, lectura.paso)
        assertEquals("Esta cuenta ya está pagada.", lectura.aviso)
        assertNull(vm.consumirSalida())
        vm.volverAMetodosTrasRechazoMixto()
        assertEquals(lectura, vm.state.value)
        coVerify(exactly = 1) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /** hz:14c40593:D4: la cuenta cambia en otra tablet mientras aquí está en «Cobrar»: se lee [texto] y ya no hay nada que cobrar. */
    private fun cerradaEnOtraTablet(cerrada: OrderDetail, texto: String) = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("no se envió", requestId = "solicitud-1", noSeCreo = true, cuentaNoCobrable = true)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cerrada)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        val lectura = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA to texto, lectura.paso to lectura.aviso)
        vm.volverAMetodosTrasRechazoMixto()
        assertEquals(lectura, vm.state.value)
    }
    @Test fun `la cuenta que otro junto manda a seguir en la otra`() = cerradaEnOtraTablet(
        cuenta().copy(status = "CANCELLED", juntadaCon = com.avoqado.pos.tables.data.CuentaDeOrigen("orden-0", "1001")),
        "Esta cuenta ya se juntó con otra. Búscala en el plano de mesas y sigue ahí.")
    @Test fun `la cancelada de verdad dice lo de siempre`() =
        cerradaEnOtraTablet(cuenta().copy(status = "CANCELLED"), "Esta cuenta está cancelada, abre una nueva.")

    @Test fun `P1 si se pierde el rechazo de mesa liquidada el reintento solo lee la cuenta`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined("Sin respuesta", "solicitud-1")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        coEvery { terminal.resolveOutcome("solicitud-1", any(), any()) } returns
            TerminalPaymentResult.Error("Cuenta liquidada", requestId = "solicitud-1", cuentaNoCobrable = true)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.failure(IOException("sin respuesta"))

        vm.recheckCardCharge()
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        assertNull(vm.estadoDeLaCuenta.value)
        vm.selectPaymentMethod(PaymentMethod.CASH, 20_000)
        vm.confirmCashPreset(20_000)
        runCurrent()

        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID"))
        vm.retry()
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        coVerify(exactly = 3) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }
    }

    @Test fun `P1 cuenta inexistente conserva el comprobante aprobado en la misma sesion hasta salir`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "parte-aprobada")
        runCurrent()
        val abono = abono("p-aprobado", 40_000).copy(method = "CREDIT_CARD")
        val conAbono = publicarSaldoTrasCobro(40_000, 60_000, listOf(abono))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = "p-aprobado", receiptAccessKey = "acceso-original", cardLastFour = "5293")
        vm.selectPaymentMethod(PaymentMethod.CARD, 40_000)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        assertEquals(60_000, vm.consumeCompletion()?.remainingBalanceCents)
        abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "parte-siguiente", continuacion = true)
        runCurrent()

        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Cuenta inexistente", requestId = "solicitud-posterior", noSeCreo = true,
                cuentaNoCobrable = true, cuentaInexistente = true)
        coEvery { terminal.printReceiptOnTerminal("terminal-1", any(), "p-aprobado", "acceso-original") } returns
            Result.success(Unit)
        vm.selectPaymentMethod(PaymentMethod.CARD, 60_000)
        vm.selectTerminalAndPay("terminal-2")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        val cerrada = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, cerrada.paso)
        assertNull(vm.estadoDeLaCuenta.value)
        assertNull(vm.comprobanteDuranteLectura("solicitud-posterior"))
        assertEquals("terminal-1", vm.comprobanteDuranteLectura("p-aprobado")?.terminalId)
        vm.imprimirComprobanteDeTarjeta("p-aprobado")
        runCurrent()
        assertEquals(cerrada, vm.state.value)
        coVerify(exactly = 1) { terminal.printReceiptOnTerminal("terminal-1", any(), "p-aprobado", "acceso-original") }

        vm.salirDeLaLecturaMixta()
        abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "sesion-nueva")
        runCurrent()
        assertNull(vm.comprobantesDeTarjeta.value["p-aprobado"])
        vm.imprimirComprobanteDeTarjeta("p-aprobado")
        runCurrent()
        coVerify(exactly = 1) { terminal.printReceiptOnTerminal(any(), any(), any(), any()) }
        coVerify(exactly = 2) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 una cuenta inexistente acreditada cierra sin un GET que siempre devolvera 404`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Cuenta inexistente", requestId = "solicitud-1", noSeCreo = true,
                cuentaNoCobrable = true, cuentaInexistente = true)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.failure(IOException("404"))

        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        val lectura = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, lectura.paso)
        assertTrue(lectura.aviso.orEmpty().contains("no existe"))
        vm.retry()
        runCurrent()
        assertEquals(lectura, vm.state.value)
        coVerify(exactly = 1) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 si se perdio el 412 su lapida usa el saldo estructurado de la orden`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined("Sin respuesta", "solicitud-1")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        coEvery { terminal.resolveOutcome("solicitud-1", any(), any()) } returns
            TerminalPaymentResult.Error("La cuenta cambió", requestId = "solicitud-1", cuentaCambio = true)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 40_000, falta = 60_000))
        vm.recheckCardCharge()
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        assertEquals(60_000, vm.estadoDeLaCuenta.value?.faltaCents)
        coVerify(exactly = 1) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 caer la red al confirmar efectivo no reserva ni envia la parte`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        servidor.value = false
        vm.confirmCashPreset(40_000)
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 caer la red en el selector de terminal no envia la parte`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        vm.fijarMontoDeLaParte(40_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        conectado.value = false
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        coVerify(exactly = 0) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 perder la conexion al guardar en Room deja el monto completo sin registrar dinero`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        vm.fijarMontoDeLaParte(40_000, true, true)
        antesDeInsertar = { servidor.value = false }
        vm.confirmCashPreset(40_000)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `R3 el lapiz no deja corto otro efectivo que pasa a liquidar con redondeo`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        every { ajustes.cashRoundingMode } returns MutableStateFlow(com.avoqado.pos.payment.domain.ModoDeRedondeo.UP)
        abrir(vm, semilla = 4_010, detalle = cuenta(total = 4_010, falta = 4_010), prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(1_500, FormaPreparadaDeMesa.Efectivo(5_000))
        vm.prepararPagoDeMesa(2_010, FormaPreparadaDeMesa.Efectivo(2_010))
        val primero = vm.preparacionDeMesa.value.pagos.first().numero
        assertEquals(2, vm.preparacionDeMesa.value.pagos.size)

        // Con $20 en la primera, la segunda liquida y pide $20.50 (hacia arriba): sus $20.10 recibidos ya no alcanzan.
        assertFalse(vm.edicionDeMesaValida(primero, 2_000))
        vm.modificarPagoDeMesa(primero, 2_000)
        assertEquals(1_500, vm.preparacionDeMesa.value.pagos.first().montoCents)
        assertTrue(vm.edicionDeMesaValida(primero, 1_900))
    }

    @Test fun `P1 efectivo tecleado por el saldo redondeado hacia arriba permite cobrar la cuenta`() = runTest {
        val vm = modelo()
        every { ajustes.cashRoundingMode } returns MutableStateFlow(com.avoqado.pos.payment.domain.ModoDeRedondeo.UP)
        abrir(vm, semilla = 6_008, detalle = cuenta(total = 6_008, falta = 6_008))
        runCurrent()

        vm.selectPaymentMethod(PaymentMethod.CARD, 6_050)
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER), 6_050)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(6_008), vm.state.value)

        vm.elegirEfectivoMixto(6_050, tecleado = true)
        assertEquals(6_050, vm.recibidoInicialMixtoCents)
        assertEquals(PaymentFlowState.CollectingCashAmount(6_008), vm.state.value)
        assertEquals(RepartoDeParte.Ok(6_008, 0, 0), vm.repartoDeParte.value)
        assertEquals(6_050 to 42, vm.efectivoACobrar(6_008))
    }

    @Test fun `P1 efectivo tecleado hacia abajo distingue minimo total y abono menor`() = runTest {
        val vm = modelo()
        every { ajustes.cashRoundingMode } returns MutableStateFlow(com.avoqado.pos.payment.domain.ModoDeRedondeo.DOWN)
        abrir(vm, semilla = 6_008, detalle = cuenta(total = 6_008, falta = 6_008))
        runCurrent()

        vm.elegirEfectivoMixto(5_999)
        assertEquals(PaymentFlowState.CollectingCashAmount(5_999), vm.state.value)
        assertEquals(5_999 to 0, vm.efectivoACobrar(5_999))
        vm.cerrarRecepcionMixta()

        vm.elegirEfectivoMixto(6_000, tecleado = true)
        assertEquals(6_000, vm.recibidoInicialMixtoCents)
        assertEquals(PaymentFlowState.CollectingCashAmount(6_008), vm.state.value)
        assertEquals(RepartoDeParte.Ok(6_008, 0, 0), vm.repartoDeParte.value)
        assertEquals(6_000 to -8, vm.efectivoACobrar(6_008))
        vm.cerrarRecepcionMixta()

        conectado.value = false
        vm.elegirEfectivoMixto(5_999)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(6_008), vm.state.value)
        assertNull(vm.repartoDeParte.value)
    }

    @Test fun `P1 el abono queda exacto y un preset redondeado hacia abajo liquida el saldo`() = runTest {
        val vm = modelo()
        every { ajustes.cashRoundingMode } returns MutableStateFlow(com.avoqado.pos.payment.domain.ModoDeRedondeo.DOWN)
        abrir(vm, semilla = 10_021, detalle = cuenta(total = 10_021, falta = 10_021))
        runCurrent()

        val primerPago = abono("p-abono", 4_013)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(total = 10_021, pagado = 4_013, falta = 6_008, pagos = listOf(primerPago)))
        coEvery {
            ordenes.recordCashPayment("orden-1", 4_013, "staff-1", 0, "CUSTOMAMOUNT", any(), null, null,
                "venue-1", any(), any(), any(), any(), 0, null, expectedRemainingCents = any())
        } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-abono", null, recordedAmountCents = 4_013))
        }
        vm.elegirEfectivoMixto(4_013)
        assertEquals(4_013 to 0, vm.efectivoACobrar(4_013))
        vm.confirmCashCustom(4_013)
        runCurrent()
        assertEquals(6_008, vm.consumeCompletion()?.remainingBalanceCents)

        abrir(vm, semilla = 6_008, detalle = cuenta(total = 10_021, pagado = 4_013, falta = 6_008, pagos = listOf(primerPago)),
            apertura = "parte-final", continuacion = true)
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(
            cuenta(total = 10_021, pagado = 10_021, falta = 0, estado = "PAID",
                pagos = listOf(primerPago, abono("p-final", 6_008))),
        )
        coEvery {
            ordenes.recordCashPayment("orden-1", 6_008, "staff-1", 0, "CUSTOMAMOUNT", any(), null, null,
                "venue-1", any(), any(), any(), any(), -8, "DOWN", expectedRemainingCents = any())
        } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-final", null, recordedAmountCents = 6_008,
                cashRetainedCents = 6_000, cashRoundingCents = -8))
        }
        val papel = slot<ReceiptData>()
        coEvery { impresora.autoPrintReceipt(capture(papel)) } returns Unit

        assertEquals(6_000 to -8, vm.efectivoACobrar(6_008))
        vm.confirmCashPreset(6_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        assertEquals(RepartoDeParte.Ok(6_008, 0, 0), vm.repartoDeParte.value)
        runCurrent()

        val exito = vm.state.value as PaymentFlowState.Success
        assertEquals(6_000, exito.totalAmount)
        assertEquals(0, exito.changeAmount)
        assertEquals(-8, exito.roundingCents)
        assertEquals(0, vm.consumeCompletion()?.remainingBalanceCents)
        assertEquals(10_021, papel.captured.total)
        val final = requireNotNull(papel.captured.pagos).single { it.montoCents == 6_008 }
        assertEquals(6_000, final.recibidoCents)
        assertEquals(-8, final.redondeoCents)
    }

    @Test fun `P2 efectivo exacto configura una sola parte por todo el saldo confirmado`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(abono("p-1", 100_000))))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }
        vm.confirmCashPreset(100_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 100_000, "staff-1", 0, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals(0, (vm.state.value as PaymentFlowState.Success).changeAmount)
    }

    @Test fun `P1 vales sin propina no guardan ni cobran si la propina sigue puesta`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        runCurrent()
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals(10_000, vm.buildPaymentContext().tipCents)
    }

    @Test fun `P1 un medio incompatible borra el reparto anterior antes de volver a elegir forma y monto`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        assertEquals(RepartoDeParte.Ok(30_000, 10_000, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), vm.repartoDeParte.value)
        assertEquals("FULLPAYMENT", vm.splitType.value)
        assertTrue(reservas.isEmpty())
        vm.elegirOtraForma()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } returns
            Result.success(OrderRepository.CashPayResult("p-1", null))
        assertEquals(RepartoDeParte.Ok(60_000, 10_000, 0), vm.fijarMontoDeLaParte(70_000, true, true))
        vm.confirmCashPreset(70_000)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 60_000, "staff-1", 10_000, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 elegir tarjeta tras el aviso de vales reparte el monto con la propina`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        vm.fijarMontoDeLaParte(40_000, true, false)
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), vm.repartoDeParte.value)

        vm.elegirOtraForma()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        assertEquals(RepartoDeParte.Ok(30_000, 10_000, 0), vm.repartoDeParte.value)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 30_000, 10_000, null, "orden-1", "staff-1",
                any(), any(), null, 100_000)
        }
    }

    @Test fun `P1 elegir efectivo tras el aviso de vales reparte lo recibido con la propina`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        vm.fijarMontoDeLaParte(40_000, true, false)
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), vm.repartoDeParte.value)

        vm.elegirOtraForma()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(total = 110_000, pagado = 110_000, falta = 0, propina = 10_000,
                estado = "PAID", pagos = listOf(abono("p-1", 100_000).copy(tipAmount = 100.0))))
        vm.confirmCashPreset(110_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 100_000, "staff-1", 10_000, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals(0, (vm.state.value as PaymentFlowState.Success).changeAmount)
    }

    @Test fun `P1 al reconectar un toque de propina pendiente espera el saldo y el reintento conserva la hoja`() = runTest {
        conectado.value = false
        val vm = modelo(pidePropina = true)
        abrir(vm, obtenerDetalle = { Result.failure(IOException("sin respuesta")) })
        runCurrent()
        assertEquals(PaymentFlowState.CollectingTip(100_000), vm.state.value)

        conectado.value = true
        vm.submitTip(10_000) // Toque de la hoja anterior, antes del turno del colector.
        assertTrue(vm.state.value is PaymentFlowState.LeyendoLaCuenta)
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)

        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 60_000, falta = 60_000))
        vm.retry()
        runCurrent()
        assertEquals(PaymentFlowState.CollectingTip(60_000), vm.state.value)
        assertEquals(60_000, vm.currentTipPercentageBaseCents())
        vm.submitTip(6_000)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(66_000), vm.state.value)
    }

    @Test fun `P1 al reconectar con propina abierta y un abono confirmado pasa directo a metodos`() = runTest {
        conectado.value = false
        val vm = modelo(pidePropina = true)
        abrir(vm, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("abono", 40_000))))
        runCurrent()
        assertEquals(PaymentFlowState.CollectingTip(100_000), vm.state.value)

        conectado.value = true
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        vm.submitTip(10_000)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
    }

    @Test fun `P1 una propina elegida aun sin red se conserva al actualizar el saldo`() = runTest {
        conectado.value = false
        val vm = modelo(pidePropina = true)
        abrir(vm, detalle = cuenta(total = 60_000, falta = 60_000))
        runCurrent()
        vm.submitTip(10_000)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(110_000), vm.state.value)

        conectado.value = true
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(70_000), vm.state.value)
    }

    // hz:14c40593:D4 (H47): así abre el cobro de cada cuenta al separar. Quién la borra: `SepararYCobrarTest`.
    @Test fun `la propina sin cobrar es de su cuenta, y borrada se vuelve a preguntar`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo(pidePropina = true)
        fun abre(orden: String, cents: Int): PaymentFlowState {
            abrir(vm, semilla = cents, detalle = cuenta(total = cents, falta = cents), orderId = orden, prepararMedios = true)
            runCurrent()
            return vm.state.value
        }
        assertEquals(PaymentFlowState.CollectingTip(24_750), abre("orden-1", 24_750))
        vm.submitTip(3_700)
        assertEquals("la nueva no la hereda", PaymentFlowState.CollectingTip(12_870), abre("orden-2", 12_870))
        assertEquals("«Volver a Mesas» la conserva", PaymentFlowState.SelectingPaymentMethod(28_450), abre("orden-1", 24_750))

        val plan = storage.leerPreparacionDeMesa("venue-1", "orden-1")!!
        assertTrue(storage.guardarPreparacionDeMesa("venue-1", "orden-1", plan.revision, plan.copy(propinaPendienteCents = 0), 0L))
        assertEquals("la original, ya separada", PaymentFlowState.CollectingTip(11_880), abre("orden-1", 11_880))
    }

    @Test fun `P1 quitar la propina de un monto sugerido deja justo el saldo que aceptan los vales`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm, semilla = 25_000, detalle = cuenta(total = 25_000, falta = 25_000))
        runCurrent()
        vm.submitTip(10_000)
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), vm.fijarMontoDeLaParte(35_000, false, false))
        assertEquals(RepartoDeParte.Ok(25_000, 0, 0), vm.quitarPropina())
    }

    @Test fun `P1 quitar la propina conserva el monto tecleado que ya cabe`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm, semilla = 25_000, detalle = cuenta(total = 25_000, falta = 25_000))
        runCurrent()
        vm.submitTip(10_000)
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), vm.fijarMontoDeLaParte(25_000, false, false))
        assertEquals(RepartoDeParte.Ok(25_000, 0, 0), vm.quitarPropina())
    }

    @Test fun `P1 abrir sin red conserva el cobro de siempre y no ofrece parcial`() = runTest {
        conectado.value = false
        val vm = modelo()
        abrir(vm)
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertEquals("Sin conexión: cobra el total con una sola forma de pago", vm.avisoPagoMixto.value)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
        assertEquals(RepartoDeParte.MontoInvalido, vm.fijarMontoDeLaParte(40_000, true, true))
        assertTrue(reservas.isEmpty())
    }

    @Test fun `P1 al volver la red ni el toque inmediato de tarjeta sale con el monto sin leer`() = runTest {
        val vm = modelo()
        conectado.value = false
        val lectura = CompletableDeferred<Result<OrderDetail>>()
        abrir(vm, obtenerDetalle = { lectura.await() })
        runCurrent()
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }

        conectado.value = true
        // No se le ha dado turno al colector de red. Los callbacks aún pueden traer la pantalla vieja.
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()

        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) { mesas.getOrderDetail("venue-1", "orden-1") }
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.LEYENDO, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)

        lectura.complete(Result.failure(IOException("sin respuesta")))
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 60_000, falta = 60_000))
        vm.retry()
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }

        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La terminal rechazó el cobro")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 60_000, 0, any(), "orden-1", any(), any(), any(), null, 60_000)
        }
        assertTrue(reservas.isEmpty())
    }

    @Test fun `P1 efectivo elegido sin red conserva el primer billete y la propina si reconecta mientras revisa disco`() = runTest {
        comprobarEfectivoSinRedMientrasRevisaDisco(saldoLeido = false)
    }

    @Test fun `P1 efectivo completo de una mesa ya leida conserva el primer billete y la propina al reconectar mientras revisa disco`() = runTest {
        comprobarEfectivoSinRedMientrasRevisaDisco(saldoLeido = true)
    }

    @Test fun `R5 el primer billete confirmado en linea permanece si cae red al revisar ajustes`() = runTest {
        val lectura = LecturaDeLaMaquina()
        val vm = modelo(maquinaDeEfectivo = lectura.maquina)
        abrir(vm, semilla = 4_000, detalle = cuenta(total = 4_000, falta = 4_000))
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(1_000)
        vm.elegirEfectivoMixto(5_000)
        runCurrent()
        try {
            lectura.pausar()
            vm.confirmCashCustom(10_000)
            runCurrent()
            assertTrue(lectura.empezo)
            servidor.value = false
            vm.confirmCashCustom(20_000)
            runCurrent()
            assertTrue(reservas.isEmpty())
            lectura.continuar()
            runCurrent()

            val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
            assertEquals(5_000, ultimo.montoCents)
            assertEquals(10_000, ultimo.recibidoCents)
            assertEquals(5_000, ultimo.cambioCents)
            assertTrue(reservas.isEmpty())

            servidor.value = true
            coEvery {
                ordenes.recordCashPayment("orden-1", 4_000, any(), 1_000, "CUSTOMAMOUNT", any(), null, null,
                    any(), any(), any(), any(), any(), expectedRemainingCents = any())
            } coAnswers {
                marcarConciliado(arg(5))
                Result.success(OrderRepository.CashPayResult(
                    paymentId = "p-primero", receiptAccessKey = null, recordedAmountCents = 4_000, recordedTipCents = 1_000,
                ))
            }
            publicarSaldoTrasCobro(5_000, 0, listOf(abono("p-primero", 4_000).copy(tipAmount = 10.0)), propina = 1_000)
            vm.finalizarUltimoPago(ultimo)
            vm.finalizarUltimoPago(ultimo)
            runCurrent()

            assertEquals(5_000, (vm.state.value as? PaymentFlowState.Success)?.changeAmount)
            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
        } finally {
            lectura.continuar()
            runCurrent()
        }
    }

    private fun TestScope.comprobarEfectivoSinRedMientrasRevisaDisco(saldoLeido: Boolean) {
        conectado.value = saldoLeido
        val saldo = if (saldoLeido) 40_000 else 60_000
        val lectura = LecturaDeLaMaquina()
        val vm = modelo(pidePropina = true, maquinaDeEfectivo = lectura.maquina)
        abrir(vm, semilla = 60_000, apertura = "parte-1", detalle = cuenta(total = 40_000, falta = 40_000))
        runCurrent()
        assertEquals(if (saldoLeido) saldo else null, vm.estadoDeLaCuenta.value?.faltaCents)
        vm.submitTip(10_000)
        conectado.value = false
        runCurrent()
        coEvery {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        } returns Result.failure(IOException("sin respuesta"))

        try {
            lectura.pausar()
            vm.confirmCashPreset(saldo + 20_000)
            runCurrent()
            assertTrue(lectura.empezo)
            vm.confirmCashPreset(saldo + 30_000)
            conectado.value = true
            vm.confirmCashPreset(saldo + 40_000) // Otro toque antes del turno del colector de reconexión.
            runCurrent()
            assertTrue("El disco sigue decidiendo y aun no hay dinero reservado", reservas.isEmpty())
            coVerify(exactly = if (saldoLeido) 1 else 0) { mesas.getOrderDetail(any(), any()) }

            lectura.continuar()
            runCurrent()

            if (saldoLeido) {
                val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
                assertEquals(saldo + 10_000, ultimo.montoCents)
                assertEquals(saldo + 20_000, ultimo.recibidoCents)
                assertEquals(10_000, ultimo.cambioCents)
                assertTrue(reservas.isEmpty())
                coVerify(exactly = 0) {
                    ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
                }
                vm.finalizarUltimoPago(ultimo)
                vm.finalizarUltimoPago(ultimo)
                runCurrent()
            }
            val captura = reservas.values.single()
            val tipo = if (saldoLeido) "CUSTOMAMOUNT" else "FULLPAYMENT"
            coVerify(exactly = 1) {
                ordenes.recordCashPayment("orden-1", saldo, "staff-1", 10_000, tipo, captura.id,
                    null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
            }
            assertEquals("PENDING", captura.syncStatus)
            assertEquals(tipo, captura.splitType)
            if (saldoLeido) {
                val pendiente = vm.state.value as PaymentFlowState.LeyendoLaCuenta
                assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA, pendiente.paso)
                assertEquals(10_000, pendiente.cambioCents)
                vm.salirDeLaLecturaMixta()
                assertEquals(false, vm.consumirSalida()?.saldoConfirmado)
            } else {
                assertEquals(10_000, (vm.state.value as PaymentFlowState.Success).changeAmount)
                assertNull(vm.consumeCompletion()?.saldoConfirmado)
            }
        } finally {
            lectura.continuar()
        }
    }

    @Test fun `P1 cerrar la apertura invalida su efectivo sin red que espera revisar el disco`() = runTest {
        conectado.value = false
        val lectura = LecturaDeLaMaquina()
        val vm = modelo(maquinaDeEfectivo = lectura.maquina)
        abrir(vm, apertura = "parte-1")
        runCurrent()

        try {
            lectura.pausar()
            vm.confirmCashPreset(110_000)
            runCurrent()
            assertTrue(lectura.empezo)
            vm.cerrarEntradaDePagoMixto("parte-1")
            vm.alSalirSinCobrar()
            conectado.value = true
            lectura.continuar()
            runCurrent()

            assertTrue(reservas.isEmpty())
            coVerify(exactly = 0) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
        } finally {
            lectura.continuar()
        }
    }

    @Test fun `P1 el billete que espera disco no se cobra con una sesion nueva en la misma sucursal`() = runTest {
        var selloDeSesion = 7L
        every { storage.generacion } answers { selloDeSesion }
        val lectura = LecturaDeLaMaquina()
        val vm = modelo(maquinaDeEfectivo = lectura.maquina)
        abrir(vm, apertura = "parte-1")
        runCurrent()
        conectado.value = false
        runCurrent()
        coEvery {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        } returns Result.failure(IOException("sin respuesta"))

        try {
            lectura.pausar()
            vm.confirmCashPreset(110_000)
            runCurrent()
            assertTrue(lectura.empezo)

            selloDeSesion++
            conectado.value = true
            lectura.continuar()
            runCurrent()
            assertTrue(reservas.isEmpty())
            coVerify(exactly = 0) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
        } finally {
            lectura.continuar()
        }
    }

    @Test fun `P1 efectivo iniciado sin red conserva su ruta al reconectar mientras espera caja`() = runTest {
        val vm = modelo()
        conectado.value = false
        abrir(vm, semilla = 60_000)
        runCurrent()

        val responder = CompletableDeferred<Unit>()
        coEvery {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        } coAnswers {
            responder.await()
            Result.failure(IOException("sin respuesta"))
        }
        vm.confirmCashPreset(70_000)
        runCurrent()
        val reserva = reservas.values.single()
        assertEquals("EN_VUELO", reserva.syncStatus)
        assertEquals(60_000, reserva.amountCents)

        conectado.value = true
        runCurrent()
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
        responder.complete(Unit)
        runCurrent()

        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
        val exito = vm.state.value as PaymentFlowState.Success
        assertTrue(exito.isQueued)
        assertEquals(10_000, exito.changeAmount)
        assertEquals(reserva.id, vm.consumeCompletion()?.parteEnCola)
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
    }

    @Test fun `P1 mesas provisionales y mesas por la cola de Mesas no cambian de ruta al volver la red`() = runTest {
        val vm = modelo()
        conectado.value = false
        abrir(vm, apertura = "provisional", provisional = true)
        runCurrent()
        conectado.value = true
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertFalse(vm.pagoMixtoDisponible.value)

        conectado.value = false
        abrir(vm, apertura = "cobro-b2b", cobroSinRed = true)
        runCurrent()
        conectado.value = true
        runCurrent()
        vm.selectPaymentMethod(PaymentMethod.CARD)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertTrue(vm.cobroDeMesaSinRed())
        assertFalse(vm.pagoMixtoDisponible.value)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
    }

    /** La CAJERA toca «Cobrar con terminal» y sigue hasta donde la pantalla la deje. */
    private fun TestScope.pagarConTarjeta(vm: PaymentFlowViewModel) {
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        if (vm.state.value is PaymentFlowState.SelectingTerminal) vm.selectTerminalAndPay("terminal-1")
        vm.ultimoPagoDeMesa?.let { vm.finalizarUltimoPago(it) }
        runCurrent()
    }

    // hz:14c40593:D4 (A12): la mesa abierta sin red y la cuenta separada sólo existen aquí. Con la red de vuelta la terminal se prendía, y al
    // SERVIDOR le llegaba la llave de este aparato, que no conoce.
    @Test fun `vuelve la red con el cobro abierto de una cuenta que sólo existe aquí, y la tarjeta no sale`() = runTest {
        for (separada in listOf(false, true)) {
            val vm = modelo()
            conectado.value = false
            abrir(vm, apertura = "separada-$separada", orderId = "llave-de-aqui", provisional = true, cobroSinRed = separada)
            runCurrent()
            conectado.value = true
            runCurrent()

            pagarConTarjeta(vm)

            coVerify(exactly = 0) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
            assertEquals("separada: $separada", PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
            assertEquals("separada: $separada", PaymentFlowViewModel.TEXTO_ABIERTA_SIN_RED.takeUnless { separada }, vm.motivoSinTarjeta())
        }
    }

    // H44: salir y volver a entrar no sirve de nada mientras siga sin internet: hasta que vuelva la red, ese consejo no se da.
    @Test fun `la mesa abierta sin internet pide internet para la tarjeta, y al volver la red dice que salga y vuelva a entrar`() = runTest {
        val vm = modelo()
        conectado.value = false
        abrir(vm, apertura = "abierta-sin-red", orderId = "llave-de-aqui", provisional = true)
        for (red in listOf(false, true, false)) {
            conectado.value = red
            runCurrent()
            assertEquals("con red: $red", if (red) PaymentFlowViewModel.TEXTO_ABIERTA_SIN_RED else PaymentFlowViewModel.TARJETA_SIN_RED, vm.motivoSinTarjeta())
            pagarConTarjeta(vm)
            assertEquals("la fila sigue apagada, con red: $red", PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        }
        coVerify(exactly = 0) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `al salir del cobro y volver a entrar, la mesa que ya subió cobra con tarjeta y con el id del SERVIDOR`() = runTest {
        val vm = modelo()
        conectado.value = false
        abrir(vm, apertura = "abierta-sin-red", orderId = "llave-de-aqui", provisional = true)
        runCurrent()
        conectado.value = true
        runCurrent()
        vm.alSalirSinCobrar()

        abrir(vm, apertura = "ya-subio")
        runCurrent()
        assertNull(vm.motivoSinTarjeta())
        pagarConTarjeta(vm)

        coVerify(exactly = 1) { terminal.sendPaymentToTerminal("terminal-1", 100_000, 0, any(), "orden-1", any(), any(), any(), any(), any(), any()) }
    }

    /** Lo que la cola trae de la cuenta del cobro: [enCamino] por subir y [rechazados] que el SERVIDOR no aceptó. */
    private fun enLaCola(tipo: String, enCamino: Int, rechazados: Int = 0) =
        com.avoqado.pos.core.data.sync.TrabajoSinResolver(enCamino + rechazados, rechazados, setOf(tipo), 0)

    /** «Pagar» abierto sin red con [local] en la tablet; hasta que sube lo de la cola, el SERVIDOR contesta [delServidor]. */
    private fun TestScope.cobroAbiertoSinRed(local: Int, delServidor: Int): PaymentFlowViewModel {
        simularDiscoDePreparacion()
        conectado.value = false
        val vm = modelo()
        abrir(vm, semilla = local, detalle = cuenta(total = delServidor, falta = delServidor), cobroSinRed = true, prepararMedios = true)
        runCurrent()
        assertEquals(local, vm.estadoDeLaCuenta.value?.faltaCents)
        return vm
    }

    private fun PaymentFlowViewModel.lectura() = state.value as? PaymentFlowState.LeyendoLaCuenta

    private fun efectivosEnLaCola(veces: Int) = coVerify(exactly = veces) { colaDeMesas.enqueue(any(), "PAY_CASH", any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }

    // hz:0dc01bdd:D1 (Codex r6 #1): el intento se guarda antes de revisar la cola. Si ahí se detiene, no salió nada: guardado, al volver a
    // entrar exigía internet y la CAJERA no podía cobrar ni quitar ese efectivo.
    @Test fun `un tropiezo al leer la cola no deja atorado el efectivo preparado sin internet`() = runTest {
        val vm = cobroAbiertoSinRed(local = 100_000, delServidor = 100_000)
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(null))
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", any()) } throws IllegalStateException("El disco no se puede leer")
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertEquals(com.avoqado.pos.tables.presentation.MESA_COBROS_SIN_LEER, vm.lectura()?.aviso)
        efectivosEnLaCola(0)

        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", any()) } returns enLaCola("UPDATE_DETAILS", 0)
        val otra = modelo()
        // Sin internet la lectura falla: si contestara, la caja se recuperaría sola y esta prueba no vería el atorón.
        abrir(otra, cobroSinRed = true, prepararMedios = true, obtenerDetalle = { Result.failure(java.io.IOException("Sin internet")) })
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), otra.state.value)
        assertEquals(listOf(100_000), otra.preparacionDeMesa.value.pagos.map { it.montoCents })
        otra.registrarPreparadosDeMesa(otra.preparacionDeMesa.value)
        runCurrent()
        efectivosEnLaCola(1)
    }

    /** Vecina: si ya se mandó a la cola, pudo quedar guardado: su intento no se suelta aunque después no se pueda leer. */
    @Test fun `el efectivo que ya se mando a la cola conserva su intento aunque reintentar tropiece`() = runTest {
        val vm = cobroAbiertoSinRed(local = 100_000, delServidor = 100_000)
        vm.prepararPagoDeMesa(100_000, FormaPreparadaDeMesa.Efectivo(null))
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", any()) } returns enLaCola("UPDATE_DETAILS", 0)
        coEvery { colaDeMesas.enqueue(any(), "PAY_CASH", any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws IllegalStateException("contadores")
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        val llave = vm.preparacionDeMesa.value.intento?.llave
        assertNotNull(llave)
        coEvery { colaDeMesas.tieneElIntento(any()) } throws IllegalStateException("El disco no se puede leer")
        vm.retry()
        runCurrent()
        assertEquals(com.avoqado.pos.tables.presentation.MESA_COBROS_SIN_LEER, vm.lectura()?.aviso)
        assertEquals(llave, vm.preparacionDeMesa.value.intento?.llave)
    }

    // hz:14c40593:D4: hasta que sube su separación, el SERVIDOR sigue contando los $247.50 completos.
    @Test fun `al volver la red, la cuenta separada espera a que suba su separación antes de leerse`() = runTest {
        var porSubir = 1
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-1")) } answers { enLaCola("SPLIT_ORDER", porSubir) }
        val vm = cobroAbiertoSinRed(local = 15_840, delServidor = 24_750)

        conectado.value = true
        runCurrent()
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }

        porSubir = 0
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 15_840, falta = 15_840))
        advanceTimeBy(300)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(15_840), vm.state.value)
        assertEquals(15_840, vm.estadoDeLaCuenta.value?.faltaCents)
    }

    // Visto en la D3 (24-dic): al confirmar la cola el efectivo de la cuenta completa, `TableSyncCoordinator` da la mesa por terminada, y el
    // cobro se quedaba para siempre en «Cobro guardado sin conexión», sin ticket ni cambio, con el dinero ya en el SERVIDOR.
    @Test fun `D11 el efectivo que la cola confirma enseña el cobro aunque la mesa ya se haya dado por terminada`() =
        cobraPorLaColaYTerminaLaMesa(alEncolar = false)

    // Lo mismo si la cola confirma antes de que el cobro alcance a ponerse a esperarla.
    @Test fun `D11 el efectivo que la cola confirma de inmediato enseña el cobro`() = cobraPorLaColaYTerminaLaMesa(alEncolar = true)

    private fun cobraPorLaColaYTerminaLaMesa(alEncolar: Boolean) = runTest {
        val papel = slot<ReceiptData>()
        coEvery { impresora.autoPrintReceipt(capture(papel)) } returns Unit
        val vm = cobraPorLaCola(alEncolar) { sesion.finalizar("venue-1", setOf("orden-1")) }

        val cobro = vm.state.value as? PaymentFlowState.Success
        assertEquals("fue ${vm.state.value}", 30_000, cobro?.totalAmount)
        assertEquals("ya subió", false, cobro?.isQueued)
        // Auditoría r5 #1: la cola de mesas no guarda lo recibido donde lo busca el recibo, y salía sólo «Efectivo $300.00».
        assertEquals(20_000, cobro?.changeAmount)
        val pago = requireNotNull(papel.captured.pagos).single()
        assertEquals(listOf(50_000, 20_000), listOf(pago.recibidoCents, pago.cambioCents))
    }

    // Auditoría r5: que ya no haya mesa activa se acepta; que haya OTRA, o que haya entrado otra persona, no.
    @Test fun `D11 el efectivo que la cola confirma no enseña el cobro encima de otra mesa`() = runTest {
        noEnsenaElCobro { sesion.start(requireNotNull(sesion.current()).copy(tableId = "mesa-2", orderId = "orden-2")) }
    }

    @Test fun `D11 el efectivo que la cola confirma no enseña el cobro si ya entró otra persona`() = runTest { noEnsenaElCobro { sesion.clear() } }

    private fun TestScope.noEnsenaElCobro(cambia: () -> Unit) {
        val vm = cobraPorLaCola(alEncolar = false, alConfirmar = cambia)
        assertEquals("fue ${vm.state.value}", PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA, vm.lectura()?.paso)
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
    }

    /** Cobra $300 con un billete de $500 por la cola de mesas; [alConfirmar] corre junto con la confirmación. */
    private fun TestScope.cobraPorLaCola(alEncolar: Boolean, alConfirmar: () -> Unit): PaymentFlowViewModel {
        val enCola = MutableStateFlow<String?>("PENDING")
        fun confirma() {
            publicarSaldoTrasCobro(30_000, 0, listOf(abono("p-cola", 30_000)))
            alConfirmar()
            enCola.value = "ACKED"
        }
        every { colaDeMesas.observarEstado(any()) } returns enCola
        coEvery { colaDeMesas.pagoDelServidor(any()) } returns "p-cola"
        coEvery {
            colaDeMesas.enqueue(any(), any(), any(), id = any(), cashTenderedCents = any(), changeCents = any(), splitType = any(), restanteEsperadoCents = any())
        } coAnswers {
            if (alEncolar) confirma()
            "intento-1"
        }
        val vm = cobroAbiertoSinRed(local = 30_000, delServidor = 30_000)
        conectado.value = true
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("montaje", PaymentFlowState.SelectingPaymentMethod(30_000), vm.state.value)

        vm.prepararPagoDeMesa(30_000, FormaPreparadaDeMesa.Efectivo(50_000))
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        if (!alEncolar) {
            assertEquals("montaje: ${vm.state.value}", PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA, vm.lectura()?.paso)
            confirma()
            runCurrent()
        }
        return vm
    }

    // hz:14c40593:D11: la última ronda ($100) todavía no sube y el SERVIDOR sólo conoce $200: la mesa se cobraba sin ella.
    @Test fun `D11 al volver la red, el cobro abierto espera a que suba la última ronda antes de leer la cuenta`() = runTest {
        var porSubir = 1
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-1")) } answers { enLaCola("ADD_ITEMS", porSubir) }
        val vm = cobroAbiertoSinRed(local = 30_000, delServidor = 20_000)

        conectado.value = true
        advanceTimeBy(1_000)
        runCurrent()
        assertNull(vm.estadoDeLaCuenta.value)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }

        porSubir = 0
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 30_000, falta = 30_000))
        advanceTimeBy(300)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(30_000), vm.state.value)
    }

    @Test fun `D11 si la ronda no sube, el cobro dice por qué, ofrece Reintentar y nunca enseña la cuenta sin ella`() = runTest {
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-1")) } returns enLaCola("ADD_ITEMS", 1)
        val vm = cobroAbiertoSinRed(local = 30_000, delServidor = 20_000)

        conectado.value = true
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, vm.lectura()?.paso)
        assertEquals(com.avoqado.pos.tables.presentation.CAMBIOS_SIN_SINCRONIZAR, vm.lectura()?.aviso)

        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-1")) } throws IOException("disco")
        coVerify(exactly = 0) { colaDeMesas.replayNow(any()) }
        vm.retry()
        runCurrent()
        coVerify(exactly = 1) { colaDeMesas.replayNow("venue-1") } // si no, la cola espera su reloj (hasta 60 s) y el toque no sirve de nada
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, vm.lectura()?.paso)
        assertNull(vm.lectura()?.aviso)
        assertNull(vm.estadoDeLaCuenta.value)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
    }

    // Visto en la CPAD: la ronda ya había subido y la pantalla seguía en «Reintentar», sin nada que se lo dijera a la cajera.
    @Test fun `D11 en cuanto sube la ronda, el cobro sigue solo aunque nadie toque Reintentar`() = runTest {
        var porSubir = 1
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-1")) } answers { enLaCola("ADD_ITEMS", porSubir) }
        val vm = cobroAbiertoSinRed(local = 30_000, delServidor = 30_000)

        conectado.value = true
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, vm.lectura()?.paso)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }

        porSubir = 0
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(30_000), vm.state.value)
        coVerify(exactly = 1) { mesas.getOrderDetail(any(), any()) }
    }

    // Auditoría r2 #5: ese camino terminaba antes de esperar a la cola y se quedaba en «Reintentar».
    @Test fun `D11 con una tarjeta aprobada sin confirmar, el cobro también sigue solo en cuanto sube la ronda`() = runTest {
        simularDiscoDePreparacion()
        var porSubir = 1
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-1")) } answers { enLaCola("ADD_ITEMS", porSubir) }
        val solicitud = "solicitud-aprobada"
        every { terminal.pendienteDeLaVenta("orden-1") } returns solicitud
        every { terminal.yaCobrado(solicitud) } returns true
        every { terminal.contextoDe(solicitud) } returns ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 10_000, 0)
        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } returns ConsultaDeEstado(
            ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = "p-tarjeta", orderId = "orden-1"), sinRespuesta = false,
        )
        val vm = modelo()
        abrir(vm, semilla = 30_000, detalle = cuenta(total = 30_000, pagado = 10_000, falta = 20_000, pagos = listOf(abono("p-tarjeta", 10_000))),
            prepararMedios = true)
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, vm.lectura()?.paso)
        assertEquals(com.avoqado.pos.tables.presentation.CAMBIOS_SIN_SINCRONIZAR, vm.lectura()?.aviso)

        porSubir = 0
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(20_000), vm.state.value)
    }

    // El SERVIDOR no aceptó la ronda: lo que falta no la trae. El mismo freno y el mismo texto que «Pagar» de la mesa.
    @Test fun `D11 si el SERVIDOR rechazó la ronda, el cobro abierto se cierra y lo dice`() = runTest {
        val vm = cobroAbiertoSinRed(local = 30_000, delServidor = 20_000)
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-1")) } returns enLaCola("ADD_ITEMS", 0, rechazados = 1)

        conectado.value = true
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, vm.lectura()?.paso)
        assertEquals(com.avoqado.pos.tables.presentation.MESA_CAMBIO_RECHAZADO, vm.lectura()?.aviso)
    }

    // Otra caja juntó en ésta la cuenta que recibió la ronda: la lectura ya la trae junta, pero sin esa ronda.
    @Test fun `D11 también espera lo que falta subir de una cuenta que otra caja juntó en ésta`() = runTest {
        var porSubir = 1
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-unida")) } answers { enLaCola("ADD_ITEMS", porSubir) }
        val vm = cobroAbiertoSinRed(local = 20_000, delServidor = 20_000)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } answers {
            val total = if (porSubir > 0) 25_000 else 33_000
            Result.success(cuenta(total = total, falta = total).copy(cuentasUnidas = listOf("orden-unida")))
        }

        conectado.value = true
        advanceTimeBy(5_001)
        runCurrent()
        assertNull("nunca enseña la cuenta junta sin la ronda", vm.estadoDeLaCuenta.value)
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, vm.lectura()?.paso)
        assertEquals(com.avoqado.pos.tables.presentation.CAMBIOS_SIN_SINCRONIZAR, vm.lectura()?.aviso)

        vm.retry()
        advanceTimeBy(1_000)
        porSubir = 0
        advanceTimeBy(300)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(33_000), vm.state.value)
    }

    // La cuenta que nació al separar se lee con su folio antes de que este aparato reciba el acuse: su efectivo sigue en la cola con la llave
    // con que nació aquí. Sin preguntar por ella, el cobro pedía otra vez lo que ya se cobró.
    @Test fun `D11 una cuenta separada también espera lo que está en la cola con la llave con que nació`() = runTest {
        var porSubir = 1
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("llave-de-aqui")) } answers { enLaCola("PAY_CASH", porSubir) }
        val vm = cobroAbiertoSinRed(local = 20_000, delServidor = 30_000)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } answers {
            val detalle = if (porSubir > 0) cuenta(total = 30_000, falta = 30_000)
                else cuenta(total = 30_000, pagado = 10_000, falta = 20_000, pagos = listOf(abono("p-propio", 10_000)))
            Result.success(detalle.copy(separadaDe = com.avoqado.pos.tables.data.CuentaDeOrigen("orden-0", newLocalOrderId = "llave-de-aqui")))
        }

        conectado.value = true
        advanceTimeBy(5_001)
        runCurrent()
        assertNull("nunca enseña la cuenta sin el efectivo que ya se cobró", vm.estadoDeLaCuenta.value)
        assertEquals(com.avoqado.pos.tables.presentation.CAMBIOS_SIN_SINCRONIZAR, vm.lectura()?.aviso)

        porSubir = 0
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(20_000), vm.state.value)
    }

    // hz:14c40593:D13: la propina era de toda la cuenta. Si otra persona ya cobró una parte, la última no la paga completa.
    @Test fun `D13 si otro cobró una parte después de elegir la propina, se quita y lo dice`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        val anticipo = abono("p-anticipo", 10_000)
        abrir(vm, detalle = cuenta(pagado = 10_000, falta = 90_000, pagos = listOf(anticipo)), prepararMedios = true)
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(9_000)

        val otraVez = modelo()
        abrir(otraVez, detalle = cuenta(pagado = 10_000, falta = 90_000, pagos = listOf(anticipo)), prepararMedios = true)
        runCurrent()
        assertEquals("nadie más cobró: sigue puesta", PaymentFlowState.SelectingPaymentMethod(99_000), otraVez.state.value)

        val deOtro = modelo()
        abrir(deOtro, detalle = cuenta(pagado = 50_000, falta = 50_000, pagos = listOf(anticipo, abono("p-otro", 40_000))), prepararMedios = true)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(50_000), deOtro.state.value)
        assertEquals(0, deOtro.preparacionDeMesa.value.propinaPendienteCents)
        assertEquals("Ya se cobró una parte de esta cuenta: se quitó la propina anterior de $90.00.", deOtro.avisoPagoMixto.value)
    }

    /** Una mesa de $300 con $30 de propina para toda la cuenta, elegida y sin cobrar. */
    private fun TestScope.conPropinaDeTodaLaCuenta(vm: PaymentFlowViewModel = modelo()): PaymentFlowViewModel {
        simularDiscoDePreparacion()
        abrir(vm, semilla = 30_000, detalle = cuenta(total = 30_000, falta = 30_000), prepararMedios = true)
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(3_000)
        return vm
    }

    private fun PaymentFlowViewModel.propinaPendiente() = preparacionDeMesa.value.propinaPendienteCents

    // Auditoría r2 #1: lo pagó el mismo cliente. Su pago no es de otro, y la propina que ya puso no se le vuelve a pedir.
    @Test fun `D13 lo que el cliente pagó con su tarjeta de regalo no cuenta como cobrado por otra persona`() = runTest {
        for ((propinaPagada, queda) in listOf(3_000 to 0, 0 to 3_000)) {
            val saldo = prepararSaldoDeRegalo()
            coEvery { saldo.cobrar(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns DesenlaceDeCobro.Cobrado(
                com.avoqado.pos.giftcards.data.CobroConSaldo("p-regalo", "orden-1", "M-1", amount = 100.0, tipAmount = propinaPagada / 100.0,
                    redeemed = emptyList(), orderRemaining = 200.0, orderPaymentStatus = "PARTIAL", receiptAccessKey = null, receiptUrl = null),
            )
            val vm = conPropinaDeTodaLaCuenta(modeloConSaldoDeRegalo(saldo, LecturaDeLaMaquina()))
            assertTrue(vm.cobrarConSaldo(tarjetaDeRegalo(), 10_000) is DesenlaceDeCobro.Cobrado)

            val loQueFalta = modelo()
            abrir(loQueFalta, semilla = 20_000, detalle = cuenta(total = 30_000 + propinaPagada, pagado = 10_000 + propinaPagada, falta = 20_000,
                propina = propinaPagada, pagos = listOf(abono("p-regalo", 10_000).copy(tipAmount = propinaPagada / 100.0))), prepararMedios = true)
            runCurrent()
            assertEquals("ya pagada=$propinaPagada", queda, loQueFalta.propinaPendiente())
            assertEquals(PaymentFlowState.SelectingPaymentMethod(20_000 + queda), loQueFalta.state.value)
            assertNull(loQueFalta.avisoPagoMixto.value)
            // hz:2ff61ccf:D3: es la misma persona: sin propina en lo primero, el % es de sus $300; con propina ya la dejó.
            assertEquals(if (propinaPagada > 0) 20_000 else 30_000, loQueFalta.currentTipPercentageBaseCents())
        }
    }

    // Auditoría r2 #2: con pagos preparados se revisa ahí, y por ninguna de sus dos salidas la propina de todos la paga quien queda.
    @Test fun `D13 con un pago preparado, revisar lo que cobró otra persona también quita la propina y lo dice`() = runTest {
        for (quitandolo in listOf(false, true)) {
            conPropinaDeTodaLaCuenta().prepararPagoDeMesa(33_000, FormaPreparadaDeMesa.Efectivo(null))
            val vuelta = modelo()
            abrir(vuelta, semilla = 15_000, detalle = cuenta(total = 30_000, pagado = 15_000, falta = 15_000, pagos = listOf(abono("p-de-b", 15_000))),
                prepararMedios = true)
            runCurrent()
            assertEquals("sigue puesta hasta que lo revisa", 3_000, vuelta.propinaPendiente())

            if (quitandolo) vuelta.quitarPagoDeMesa(vuelta.preparacionDeMesa.value.pagos.single().numero)
            else vuelta.confirmarPagosDeOtros(setOf("p-de-b"))
            runCurrent()

            assertEquals("quitando el pago=$quitandolo", 0, vuelta.propinaPendiente())
            assertEquals("Ya se cobró una parte de esta cuenta: se quitó la propina anterior de $30.00.", vuelta.avisoPagoMixto.value)
            assertEquals(PaymentFlowState.SelectingPaymentMethod(15_000), vuelta.state.value)
        }
    }

    @Test fun `D13 quitar un pago preparado sin que nadie más haya cobrado conserva la propina`() = runTest {
        val vm = conPropinaDeTodaLaCuenta()
        vm.prepararPagoDeMesa(33_000, FormaPreparadaDeMesa.Efectivo(null))
        vm.quitarPagoDeMesa(vm.preparacionDeMesa.value.pagos.single().numero)
        runCurrent()
        assertEquals(3_000, vm.propinaPendiente())
        assertNull(vm.avisoPagoMixto.value)
    }

    // Auditoría r2 #3: sin red la mesa abre con lo que sabe la tablet, sin la lista de pagos: lo dice que falte menos que al elegirla.
    @Test fun `D13 sin red, la propina de toda la cuenta se quita si ya falta menos que al elegirla`() = runTest {
        conPropinaDeTodaLaCuenta()
        conectado.value = false
        fun abreSinRed(falta: Int) = modelo().also { abrir(it, semilla = falta, prepararMedios = true); runCurrent() }

        assertEquals("nadie cobró", PaymentFlowState.SelectingPaymentMethod(33_000), abreSinRed(30_000).state.value)
        assertEquals("se agregó una ronda", PaymentFlowState.SelectingPaymentMethod(38_000), abreSinRed(35_000).state.value)

        val deOtro = abreSinRed(15_000)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(15_000), deOtro.state.value)
        assertEquals(0, deOtro.propinaPendiente())
        assertEquals("La cuenta bajó: se quitó la propina anterior de $30.00.", deOtro.avisoPagoMixto.value)
    }

    @Test fun `D13 sin red, un abono de este mismo cobro no quita la propina que falta cobrar`() = runTest {
        val vm = conPropinaDeTodaLaCuenta()
        vm.prepararPagoDeMesa(10_000, FormaPreparadaDeMesa.Efectivo(null))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
                Result.success(cuenta(total = 30_000, pagado = 10_000, falta = 20_000, pagos = listOf(abono("p-propio", 10_000))))
            Result.success(OrderRepository.CashPayResult("p-propio", null, remainingBalanceCents = 20_000, orderPaymentStatus = "PARTIAL"))
        }
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertEquals("el abono no llevó la propina", 3_000, vm.propinaPendiente())
        assertTrue(vm.preparacionDeMesa.value.pagos.isEmpty())

        conectado.value = false
        val sinRed = modelo()
        abrir(sinRed, semilla = 20_000, prepararMedios = true)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(23_000), sinRed.state.value)
    }

    // Auditoría r2 #4: ahí la pantalla se cierra con el rechazo; quitarla en ese momento era quitarla sin decirlo.
    @Test fun `D13 si el SERVIDOR rechazó una ronda, la propina se quita hasta que se puede decir`() = runTest {
        conPropinaDeTodaLaCuenta()
        var rechazados = 1
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-1")) } answers { enLaCola("ADD_ITEMS", 0, rechazados) }
        fun abre() = modelo().also {
            abrir(it, semilla = 15_000, detalle = cuenta(total = 30_000, pagado = 15_000, falta = 15_000, pagos = listOf(abono("p-de-b", 15_000))),
                prepararMedios = true)
            runCurrent()
        }
        val conRechazo = abre()
        assertEquals(com.avoqado.pos.tables.presentation.MESA_CAMBIO_RECHAZADO, conRechazo.lectura()?.aviso)
        assertEquals(3_000, conRechazo.propinaPendiente())

        rechazados = 0
        val resuelta = abre()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(15_000), resuelta.state.value)
        assertEquals("Ya se cobró una parte de esta cuenta: se quitó la propina anterior de $30.00.", resuelta.avisoPagoMixto.value)
    }

    /**
     * «Pagar» sin red en una mesa de $300 que la tablet no puede dar por buena sola: la propina se elige antes de leer la cuenta. Luego
     * vuelve la red y el SERVIDOR contesta [leer].
     */
    private fun TestScope.eligePropinaSinLeerYVuelveLaRed(
        propina: Int = 3_000,
        leer: () -> Result<OrderDetail> = { Result.success(cuenta(total = 30_000, falta = 30_000)) },
    ): PaymentFlowViewModel {
        conectado.value = false
        val vm = modelo(pidePropina = true)
        abrir(vm, semilla = 30_000, prepararMedios = true, requiereLectura = true, obtenerDetalle = { leer() })
        runCurrent()
        assertEquals(PaymentFlowState.CollectingTip(30_000), vm.state.value)
        vm.submitTip(propina)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(30_000 + propina), vm.state.value)

        conectado.value = true
        runCurrent()
        return vm
    }

    // hz:2ff61ccf:D2: «Pagar $330» sin red pasaba a pedir $300 al leer la cuenta, sin decir nada. Un anticipo de antes no es de otra persona.
    @Test fun `D2 la propina elegida sin red sigue puesta al volver la red y al volver a abrir la mesa`() = runTest {
        val conAnticipo = cuenta(total = 40_000, pagado = 10_000, falta = 30_000, pagos = listOf(abono("p-anticipo", 10_000)))
        for (detalle in listOf(cuenta(total = 30_000, falta = 30_000), conAnticipo)) {
            simularDiscoDePreparacion()
            val vm = eligePropinaSinLeerYVuelveLaRed { Result.success(detalle) }
            assertEquals("pagado antes=${detalle.payments.size}", 3_000, vm.propinaPendiente())
            assertEquals(PaymentFlowState.SelectingPaymentMethod(33_000), vm.state.value)
            assertNull(vm.avisoPagoMixto.value)

            val otraVez = modelo(pidePropina = true)
            abrir(otraVez, semilla = 30_000, detalle = detalle, prepararMedios = true)
            runCurrent()
            assertEquals(3_000, otraVez.propinaPendiente())
            assertEquals(PaymentFlowState.SelectingPaymentMethod(33_000), otraVez.state.value)
        }
    }

    @Test fun `D2 si la primera lectura falla, reintentar conserva la propina elegida sin red`() = runTest {
        simularDiscoDePreparacion()
        var contesta = false
        val vm = eligePropinaSinLeerYVuelveLaRed {
            if (contesta) Result.success(cuenta(total = 30_000, falta = 30_000)) else Result.failure(IOException("sin respuesta"))
        }
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, vm.lectura()?.paso)

        contesta = true
        vm.retry()
        runCurrent()
        assertEquals(3_000, vm.propinaPendiente())
        assertEquals(PaymentFlowState.SelectingPaymentMethod(33_000), vm.state.value)
    }

    @Test fun `D2 si otro cobró una parte mientras no había red, la propina elegida sin leer la cuenta se quita y lo dice`() = runTest {
        simularDiscoDePreparacion()
        val vm = eligePropinaSinLeerYVuelveLaRed {
            Result.success(cuenta(total = 30_000, pagado = 15_000, falta = 15_000, pagos = listOf(abono("p-de-b", 15_000))))
        }
        assertEquals(PaymentFlowState.SelectingPaymentMethod(15_000), vm.state.value)
        assertEquals(0, vm.propinaPendiente())
        assertEquals("La cuenta cambió: ahora faltan $150.00. Ya se cobró una parte de esta cuenta: se quitó la propina anterior de $30.00.", vm.avisoPagoMixto.value)
    }

    /** «Pagar» sin red en una mesa de la que la tablet ya había salido al plano: abre sin leer la cuenta, con [falta] según la tablet. */
    private fun TestScope.abreSinLeer(falta: Int, estrellas: Boolean = false, propina: Boolean = false,
        delServidor: OrderDetail = cuenta(total = falta, falta = falta)): PaymentFlowViewModel {
        conectado.value = false
        val vm = modelo(pideRevision = estrellas, pidePropina = propina)
        abrir(vm, semilla = falta, detalle = delServidor, prepararMedios = true, requiereLectura = true)
        runCurrent()
        return vm
    }

    // Auditoría r3 #1, #3 y #6: con estrellas, sólo con propina o sin ninguna de las dos, la propina guardada se decide igual.
    @Test fun `D13 sin red, una mesa ya usada recuerda su propina, la suma al total y no la vuelve a preguntar`() = runTest {
        for ((estrellas, propina) in listOf(true to true, false to true, false to false)) {
            conPropinaDeTodaLaCuenta()
            val vm = abreSinLeer(30_000, estrellas, propina)
            assertEquals("estrellas=$estrellas propina=$propina", PaymentFlowState.SelectingPaymentMethod(33_000), vm.state.value)

            conectado.value = true
            runCurrent()
            assertEquals(PaymentFlowState.SelectingPaymentMethod(33_000), vm.state.value)
            assertEquals(3_000, vm.propinaPendiente())
            assertNull(vm.avisoPagoMixto.value)
        }
    }

    @Test fun `D13 sin red, una mesa ya usada quita la propina si ya falta menos que al elegirla`() = runTest {
        for ((estrellas, propina) in listOf(true to true, false to true, false to false)) {
            conectado.value = true
            conPropinaDeTodaLaCuenta()
            val vm = abreSinLeer(15_000, estrellas, propina)
            assertEquals("estrellas=$estrellas propina=$propina", 0, vm.propinaPendiente())
            // Ya no trae ninguna: se pregunta como en cualquier cuenta.
            if (propina) {
                assertTrue(vm.state.value is PaymentFlowState.CollectingTip)
                vm.cerrarPropina()
            }
            assertEquals(PaymentFlowState.SelectingPaymentMethod(15_000), vm.state.value)
            assertEquals("La cuenta bajó: se quitó la propina anterior de $30.00.", vm.avisoPagoMixto.value)
        }
    }

    // Auditoría r4 #2: cobrada sin red, su propina seguía guardada y el siguiente cobro sin red de esa cuenta la sumaba otra vez.
    @Test fun `D13 la propina que ya se cobró sin red no se suma al siguiente cobro de esa cuenta`() = runTest {
        conPropinaDeTodaLaCuenta()
        coEvery {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        } returns Result.failure(IOException("sin respuesta"))
        val ticket = slot<ReceiptData>()
        coEvery { impresora.autoPrintReceipt(capture(ticket)) } returns Unit
        val vm = abreSinLeer(30_000)
        vm.confirmCashPreset(33_000)
        runCurrent()
        assertTrue("montaje: quedó por subir, fue ${vm.state.value}", (vm.state.value as? PaymentFlowState.Success)?.isQueued == true)
        assertEquals(listOf(30_000 to 3_000), reservas.values.map { it.amountCents to it.tipCents })
        assertEquals("el ticket de este cobro sí la lleva", 3_000, ticket.captured.tipAmount)

        // En otra caja agregan $300 y la red sigue caída: se piden los $300 nuevos, sin la propina que ya se pagó.
        assertEquals(PaymentFlowState.SelectingPaymentMethod(30_000), abreSinLeer(30_000).state.value)
    }

    // Auditoría r3 #5: quien paga lo que falta elige lo mismo que ya se había quitado. Es suya: no se quita otra vez.
    @Test fun `D2 la propina elegida sin red se queda aunque sea igual a la que se quitó`() = runTest {
        conPropinaDeTodaLaCuenta()
        val vm = abreSinLeer(15_000, propina = true,
            delServidor = cuenta(total = 30_000, pagado = 15_000, falta = 15_000, pagos = listOf(abono("p-de-b", 15_000))))
        vm.submitTip(3_000)
        vm.descartarAvisoPagoMixto()

        conectado.value = true
        runCurrent()
        assertEquals(3_000, vm.propinaPendiente())
        assertEquals(PaymentFlowState.SelectingPaymentMethod(18_000), vm.state.value)
        assertNull(vm.avisoPagoMixto.value)
    }

    @Test fun `D2 si la mesa ya traía pagos preparados, sin red no pregunta otra propina y manda lo guardado`() = runTest {
        val antes = conPropinaDeTodaLaCuenta()
        antes.prepararPagoDeMesa(33_000, FormaPreparadaDeMesa.Efectivo(null))
        val guardada = antes.preparacionDeMesa.value

        val vm = abreSinLeer(30_000, propina = true)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(33_000), vm.state.value)
        conectado.value = true
        runCurrent()
        assertEquals(guardada, vm.preparacionDeMesa.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(33_000), vm.state.value)
    }

    // Auditoría r3 #2: el total cambiaba en silencio con la cajera ya diciéndole el anterior al cliente.
    @Test fun `D2 si la cuenta cambió mientras no había red, al volver lo dice, también tras un reintento`() = runTest {
        simularDiscoDePreparacion()
        var contesta = false
        val vm = eligePropinaSinLeerYVuelveLaRed {
            if (contesta) Result.success(cuenta(total = 35_000, falta = 35_000)) else Result.failure(IOException("sin respuesta"))
        }
        contesta = true
        vm.retry()
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(38_000), vm.state.value)
        assertEquals("La cuenta cambió: ahora faltan $350.00", vm.avisoPagoMixto.value)
    }

    // Auditoría r3 #4: sin red la tablet no tiene la lista de pagos, y el anticipo de antes parecía de otra persona.
    @Test fun `D13 preparar el efectivo sin red no hace pasar un anticipo por pago de otra persona`() = runTest {
        simularDiscoDePreparacion()
        val conAnticipo = cuenta(total = 40_000, pagado = 10_000, falta = 30_000, pagos = listOf(abono("p-anticipo", 10_000)))
        val antes = modelo()
        abrir(antes, semilla = 30_000, detalle = conAnticipo, prepararMedios = true)
        runCurrent()
        antes.abrirPropinaDesdeElCobro()
        antes.submitTip(3_000)

        conectado.value = false
        val vm = modelo()
        abrir(vm, semilla = 30_000, detalle = conAnticipo, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(33_000, FormaPreparadaDeMesa.Efectivo(null))
        assertEquals(listOf(33_000), vm.preparacionDeMesa.value.pagos.map { it.montoCents })

        conectado.value = true
        runCurrent()
        assertEquals(0, vm.preparacionDeMesa.value.cobradoPorOtrosCents(vm.estadoDeLaCuenta.value!!.pagos))
        assertEquals(3_000, vm.propinaPendiente())
    }

    @Test fun `D2 la propina elegida sin red que ya se pagó no revive si queda algo por cobrar`() = runTest {
        simularDiscoDePreparacion()
        val vm = eligePropinaSinLeerYVuelveLaRed()
        vm.prepararPagoDeMesa(33_000, FormaPreparadaDeMesa.Efectivo(null))
        assertEquals(listOf(33_000), vm.preparacionDeMesa.value.pagos.map { it.montoCents })
        // Mientras se registra, en otra tablet agregan $100.
        val queda = cuenta(total = 43_000, pagado = 33_000, falta = 10_000, propina = 3_000,
            pagos = listOf(abono("p-propio", 30_000).copy(tipAmount = 30.0)))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(queda)
            Result.success(OrderRepository.CashPayResult("p-propio", null, remainingBalanceCents = 10_000, orderPaymentStatus = "PARTIAL"))
        }
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertEquals(0, vm.propinaPendiente())
        assertEquals(10_000, vm.consumeCompletion()?.remainingBalanceCents)

        abrir(vm, semilla = 10_000, detalle = queda, continuacion = true, prepararMedios = true)
        runCurrent()
        assertEquals(0, vm.propinaPendiente())
        assertEquals(PaymentFlowState.SelectingPaymentMethod(10_000), vm.state.value)
    }

    @Test fun `D2 sin propina, al volver la red no se guarda nada y sólo se dice que la cuenta cambió`() = runTest {
        simularDiscoDePreparacion()
        val vm = eligePropinaSinLeerYVuelveLaRed(propina = 0) {
            Result.success(cuenta(total = 30_000, pagado = 15_000, falta = 15_000, pagos = listOf(abono("p-de-b", 15_000))))
        }
        assertEquals(PaymentFlowState.SelectingPaymentMethod(15_000), vm.state.value)
        assertEquals("La cuenta cambió: ahora faltan $150.00", vm.avisoPagoMixto.value)
        verify(exactly = 0) { storage.guardarPreparacionDeMesa(any(), any(), any(), any(), any()) }
    }

    // Con una ronda rechazada no se cobra: guardar o quitar la propina ahí sería hacerlo sin decirlo.
    @Test fun `D2 si la cuenta leída no se puede cobrar, la propina elegida sin red no se guarda ni se quita`() = runTest {
        simularDiscoDePreparacion()
        coEvery { colaDeMesas.trabajoSinResolverDeLaOrden("venue-1", setOf("orden-1")) } returns enLaCola("ADD_ITEMS", 0, 1)
        val vm = eligePropinaSinLeerYVuelveLaRed()
        assertEquals(com.avoqado.pos.tables.presentation.MESA_CAMBIO_RECHAZADO, vm.lectura()?.aviso)
        assertNull(vm.avisoPagoMixto.value)
        verify(exactly = 0) { storage.guardarPreparacionDeMesa(any(), any(), any(), any(), any()) }
    }

    // hz:14c40593:D4 (H71, visto en la tableta): sin internet, cobrar lo que le quedó a la original dejaba a la cajera viendo un círculo hasta
    // que volvía la red. Termina como la cuenta nueva: «Pago exitoso», su cambio y su ticket.
    private class CobroEnMesas(val tipo: String, val payload: kotlinx.serialization.json.JsonObject, val llave: String) {
        operator fun get(campo: String) = payload[campo]?.toString()
    }
    private val cobrosEnMesas = mutableListOf<CobroEnMesas>()
    private val ticketsDeMesa = mutableListOf<ReceiptData>()

    private fun TestScope.originalConSuSeparacionEnLaCola(alGuardar: suspend () -> Unit = {}): PaymentFlowViewModel {
        simularDiscoDePreparacion()
        coEvery {
            colaDeMesas.enqueue(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            cobrosEnMesas += CobroEnMesas(arg(1), arg(2), arg(3))
            alGuardar()
            arg<String>(3)
        }
        coEvery { impresora.autoPrintReceipt(capture(ticketsDeMesa)) } returns Unit
        conectado.value = false
        val vm = modelo()
        abrir(vm, semilla = 15_840, detalle = cuenta(total = 24_750, falta = 24_750), cobroSinRed = true, separacion = true, prepararMedios = true)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(15_840), vm.state.value)
        return vm
    }

    private fun TestScope.quedoPagadaConUnSoloCobro(vm: PaymentFlowViewModel, cambio: Int) {
        val cobro = cobrosEnMesas.single()
        val exito = vm.state.value as PaymentFlowState.Success
        assertEquals(listOf(15_840, cambio, true), listOf(exito.totalAmount, exito.changeAmount ?: 0, exito.isQueued))
        assertEquals("el id de la fila es la llave del cobro", com.avoqado.pos.payment.data.model.ColaDelCobro.Outbox(cobro.llave), exito.colaDelCobro)
        assertEquals(listOf("PAY_CASH", "\"orden-1\"", "15840", "15840"),
            listOf(cobro.tipo, cobro["orderId"], cobro["amountCents"], cobro["expectedBalanceBeforeCents"]))
        assertTrue("nada en la cola de cobros", reservas.isEmpty())
        coVerify(exactly = 0) { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) }

        val ticket = ticketsDeMesa.single()
        assertEquals("sólo lo que le quedó", listOf("Cuenta Mesa 1" to 15_840), ticket.items.map { it.name to it.totalPrice })
        assertEquals(15_840, ticket.total)

        val hecho = requireNotNull(vm.consumeCompletion())
        assertNull(hecho.parteEnCola)
        assertTrue("la mesa se suelta", hecho.liquidaLaMesa())
    }

    @Test fun `sin internet la original separada se cobra exacta y dice Pago exitoso`() = runTest {
        val vm = originalConSuSeparacionEnLaCola()
        vm.confirmCashPreset(15_840)
        vm.confirmCashPreset(15_840) // el segundo toque no es otro cobro
        runCurrent()
        quedoPagadaConUnSoloCobro(vm, cambio = 0)
    }

    @Test fun `sin internet la original separada dice cuánto cambio dar`() = runTest {
        val vm = originalConSuSeparacionEnLaCola()
        vm.confirmCashPreset(20_000)
        runCurrent()
        quedoPagadaConUnSoloCobro(vm, cambio = 4_160)
    }

    @Test fun `si la red vuelve mientras se guarda el cobro de la original, sigue siendo uno`() = runTest {
        val disco = CompletableDeferred<Unit>()
        val vm = originalConSuSeparacionEnLaCola(alGuardar = { disco.await() })
        vm.confirmCashPreset(20_000)
        runCurrent()
        assertFalse("«Pago exitoso» sólo con el cobro ya guardado", vm.state.value is PaymentFlowState.Success)

        conectado.value = true
        vm.confirmCashPreset(20_000)
        runCurrent()
        disco.complete(Unit)
        runCurrent()
        quedoPagadaConUnSoloCobro(vm, cambio = 4_160)
    }

    @Test fun `P1 aviso de red aparece y se retira sin tocar dinero en el selector de mesa`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        assertNull(vm.avisoPagoMixto.value)
        assertTrue(vm.pagoMixtoDisponible.value)

        servidor.value = false
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals("Sin conexión: cobra el total con una sola forma de pago", vm.avisoPagoMixto.value)
        servidor.value = true
        runCurrent()
        assertNull(vm.avisoPagoMixto.value)
        assertTrue(vm.pagoMixtoDisponible.value)
        coVerify(exactly = 1) { mesas.getOrderDetail(any(), any()) }
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertTrue(reservas.isEmpty())
    }

    @Test fun `P1 sin acceso al servidor Cobrar y Dividir conservan su ruta sin aviso de pago mixto`() = runTest {
        servidor.value = false
        val vm = modelo()
        abrir(vm, desdeMesa = false, apertura = "cobrar")
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertNull(vm.avisoPagoMixto.value)
        abrir(vm, split = "CUSTOMAMOUNT", apertura = "dividir")
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(30_000), vm.state.value)
        assertNull(vm.avisoPagoMixto.value)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
    }

    // hz:08ce1314:D1 (Codex r1 #1): la hoja enseñaba $300 y «Elegir método» abría por los $1,000 de la cuenta.
    @Test fun `P1 dividir con un pago preparado sin registrar cobra la parte y no la cuenta entera`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, prepararMedios = true, apertura = "pagar")
        runCurrent()
        vm.prepararPagoDeMesa(20_000, FormaPreparadaDeMesa.Efectivo(null))
        runCurrent()
        assertEquals(1, vm.preparacionDeMesa.value.pagos.size)

        abrir(vm, split = "CUSTOMAMOUNT", desdeMesa = false, apertura = "dividir")
        runCurrent()

        assertEquals("CUSTOMAMOUNT", vm.splitType.value)
        assertEquals(30_000, (vm.state.value as PaymentFlowState.SelectingPaymentMethod).amount)
    }

    @Test fun `P1 abrir dentro de Dividir no cambia como cobra esa parte`() = runTest {
        val vm = modelo()
        abrir(vm, split = "CUSTOMAMOUNT")
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(30_000), vm.state.value)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
    }

    @Test fun `P1 pagar un paquete no ofrece parcial ni convierte el pago a CUSTOMAMOUNT`() = runTest {
        val vm = modelo()
        abrir(vm, tipo = CartItemType.CreditPack("paquete-1"))
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals("FULLPAYMENT", vm.splitType.value)
    }

    @Test fun `P1 una cuenta de tarjetas detectada en el GET no ofrece capturar un importe parcial`() = runTest {
        val vm = modelo()
        abrir(vm, detalle = cuenta().copy(esCuentaDeTarjetas = true))
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
    }

    @Test fun `P1 un pedido de plataforma detectado en el GET no ofrece capturar un importe parcial`() = runTest {
        val vm = modelo()
        abrir(vm, detalle = cuenta().copy(source = "RAPPI"))
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
    }

    @Test fun `P1 una cuenta cancelada con saldo no permite cobrar ni reservar`() = runTest {
        comprobarCuentaCerrada(cuenta().copy(status = "CANCELLED"), "cancelada")
    }

    @Test fun `P1 una cuenta cancelada en cero no registra un cierre de cero`() = runTest {
        comprobarCuentaCerrada(cuenta(total = 0, falta = 0).copy(status = "CANCELLED"), "cancelada")
    }

    @Test fun `P1 una cuenta borrada no permite cobrar ni reservar`() = runTest {
        comprobarCuentaCerrada(cuenta().copy(status = "DELETED"), "cerrada")
    }

    @Test fun `P1 una cuenta con pago reembolsado no permite cobrar ni reservar`() = runTest {
        comprobarCuentaCerrada(cuenta(estado = "REFUNDED"), "cerrada")
    }

    private fun TestScope.comprobarCuentaCerrada(detalle: OrderDetail, aviso: String) {
        val vm = modelo()
        abrir(vm, detalle = detalle)
        runCurrent()
        val alAbrir = vm.state.value
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } returns
            Result.success(OrderRepository.CashPayResult("p-1", null))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Prueba de la barrera antes del envío")
        val importe = requireNotNull(detalle.preBillBalance).remainingBalanceCents
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        vm.confirmCashPreset(importe)
        runCurrent()
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
        runCurrent()
        assertTrue(alAbrir is PaymentFlowState.Error && alAbrir.message.contains(aviso))
        assertFalse(vm.pagoMixtoDisponible.value)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 una cuenta en cero no se convierte en pago mixto aunque el carrito mostrara saldo`() = runTest {
        val vm = modelo()
        abrir(vm, detalle = cuenta(total = 0, falta = 0))
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(0), vm.state.value)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }
        vm.confirmCashPreset(0)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 0, "staff-1", 0, "FULLPAYMENT",
                any(), null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 un caller que no habilito pago mixto conserva la entrada anterior`() = runTest {
        val vm = modelo(pideRevision = true)
        abrir(vm, desdeMesa = false)
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
    }

    @Test fun `P1 sin lectura se reintenta el GET sin enviar dinero`() = runTest {
        val vm = modelo()
        val lectura = CompletableDeferred<Result<OrderDetail>>()
        abrir(vm, obtenerDetalle = { lectura.await() })
        runCurrent()
        vm.confirmCashPreset(100_000)
        runCurrent()
        lectura.complete(Result.failure(IOException("servidor colgado")))
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta())
        vm.retry()
        runCurrent()
        assertTrue(vm.pagoMixtoDisponible.value)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 una parte cierra su reserva antes de releer y no muestra resultado intermedio`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()

        val lectura = CompletableDeferred<Result<OrderDetail>>()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { lectura.await() }
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
        }

        try {
            assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
            vm.confirmCashPreset(40_000)
            runCurrent()

            coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
            coVerify(exactly = 1) { dao.borrarSiEnVuelo(any()) }
            assertEquals("SYNCED", reservas.values.single().syncStatus)
            assertFalse(vm.state.value is PaymentFlowState.Success)
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }

            lectura.complete(Result.success(cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-1", 40_000)))))
            runCurrent()
            assertFalse(vm.state.value is PaymentFlowState.Success)
            coVerify(exactly = 1) { dao.borrarSiEnVuelo(any()) }
            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
        } finally {
            lectura.complete(Result.failure(IOException("limpiar prueba")))
            runCurrent()
        }
    }

    @Test fun `P1 si falla la lectura tras un efectivo solo se reintenta el GET`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.failure(IOException("respuesta perdida"))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }

        vm.confirmCashPreset(110_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        val lecturaFallida = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, lecturaFallida.paso)
        assertEquals(10_000, lecturaFallida.cambioCents)
        assertNull(vm.consumeCompletion())
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        coVerify(exactly = 0) { ordenes.consultarSelloDeLaVenta(any()) }

        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 1, estado = "PAID", pagos = listOf(abono("p-1", 100_000))))
        vm.retry()
        runCurrent()

        assertEquals(10_000, (vm.state.value as PaymentFlowState.Success).changeAmount)
        assertEquals(true, vm.consumeCompletion()?.saldoConfirmado)
        assertNull(vm.consumeCompletion())
        coVerify(exactly = 3) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
    }

    @Test fun `R3 el efectivo final conserva la cuenta al esperar recibo y permite recuperar la lectura`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 5_000, detalle = cuenta(total = 5_000, falta = 5_000))
        runCurrent()
        val lectura = CompletableDeferred<Result<OrderDetail>>()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { lectura.await() }
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-final", null, recordedAmountCents = 5_000))
        }

        try {
            vm.elegirEfectivoExactoMixto(5_000)
            val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
            vm.finalizarUltimoPago(ultimo)
            runCurrent()
            val leyendo = vm.state.value as PaymentFlowState.LeyendoLaCuenta
            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.LEYENDO, leyendo.paso)
            assertEquals(ultimo.montoCents, leyendo.ultimoPagoDeMesa?.montoCents)
            assertEquals(ultimo.recibidoCents, leyendo.ultimoPagoDeMesa?.recibidoCents)
            vm.cancelarVenta()
            vm.salirDeLaLecturaMixta()
            runCurrent()
            assertFalse(vm.debeSalir.value)
            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.LEYENDO, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)

            lectura.complete(Result.failure(IOException("sin respuesta")))
            runCurrent()
            val reintento = vm.state.value as PaymentFlowState.LeyendoLaCuenta
            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, reintento.paso)
            assertTrue(reintento.esperaReciboDeMesa)
            assertTrue(reintento.ultimoPagoDeMesa === leyendo.ultimoPagoDeMesa)
            vm.cancelarVenta()
            assertFalse(vm.debeSalir.value)
            publicarSaldoTrasCobro(5_000, 0, listOf(abono("p-final", 5_000)))
            vm.retry()
            runCurrent()

            assertEquals("p-final", (vm.state.value as? PaymentFlowState.Success)?.paymentId)
            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
        } finally {
            lectura.complete(Result.failure(IOException("limpiar prueba")))
            runCurrent()
        }
    }

    @Test fun `R4 si el GET final falla la caja puede volver a Mesas conservando el pago confirmado`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 5_000, detalle = cuenta(total = 5_000, falta = 5_000))
        runCurrent()
        val lectura = CompletableDeferred<Result<OrderDetail>>()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { lectura.await() }
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-final", null,
                remainingBalanceCents = 0, orderPaymentStatus = "PAID", recordedAmountCents = 5_000))
        }

        try {
            vm.elegirEfectivoExactoMixto(5_000)
            vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
            runCurrent()
            vm.salirDeLaLecturaMixta()
            assertFalse(vm.debeSalir.value)
            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.LEYENDO, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)

            lectura.complete(Result.failure(IOException("sin respuesta")))
            runCurrent()
            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
            vm.salirDeLaLecturaMixta()

            assertTrue(vm.debeSalir.value)
            val registrado = requireNotNull(vm.consumirSalida())
            assertEquals("orden-1", registrado.orderId)
            assertEquals(false, registrado.saldoConfirmado)
            assertEquals(0, registrado.remainingBalanceCents)
            assertTrue(registrado.saldoDelServidor)
            assertEquals("orden-1", sesion.current()?.orderId)
            assertNull(vm.consumirSalida())
            assertEquals("SYNCED", reservas.values.single().syncStatus)
            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        } finally {
            lectura.complete(Result.failure(IOException("limpiar prueba")))
            runCurrent()
        }
    }

    @Test fun `P1 una lectura que no contesta pasa a reintento sin repetir el cobro`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val sinRespuesta = CompletableDeferred<Result<OrderDetail>>()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { sinRespuesta.await() }
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }

        try {
            vm.confirmCashPreset(110_000)
            vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
            runCurrent()
            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.LEYENDO,
                (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
            advanceTimeBy(5_001)
            runCurrent()

            val lecturaFallida = vm.state.value as PaymentFlowState.LeyendoLaCuenta
            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, lecturaFallida.paso)
            assertEquals(10_000, lecturaFallida.cambioCents)
            assertNull(vm.consumeCompletion())
            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
        } finally {
            sinRespuesta.complete(Result.failure(IOException("limpiar prueba")))
            runCurrent()
        }
    }

    /** hz:2d85d6fc:D20: con $400 pagados la clienta seguía leyendo «Total $1,000.00», y el «Gracias» decía sólo $600. */
    @Test fun `D20 la clienta lee lo que falta tras una parte, y el Gracias dice toda la cuenta`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "parte-1")
        runCurrent()
        assertEquals("Total" to 100_000, (pantallaDelCliente.content.value as CustomerContent.Total).let { it.etiqueta to it.totalCents })
        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            if (arg<Int>(1) == 40_000) {
                Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
            } else {
                Result.success(OrderRepository.CashPayResult("p-2", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
            }
        }
        val conAbono = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-1", 40_000)))
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(conAbono)
        vm.confirmCashPreset(40_000)
        runCurrent()
        vm.consumeCompletion()

        abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "parte-2", continuacion = true)
        runCurrent()
        assertEquals("Falta por pagar" to 60_000, (pantallaDelCliente.content.value as CustomerContent.Total).let { it.etiqueta to it.totalCents })

        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID",
                pagos = listOf(abono("p-1", 40_000), abono("p-2", 60_000))))
        vm.confirmCashPreset(60_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        val gracias = pantallaDelCliente.content.value as CustomerContent.Done
        assertEquals(100_000 to 60_000, gracias.totalCents to gracias.ultimoPagoCents)
    }

    /** Auditoría r1 de hz:2d85d6fc:D20: en $0.00 también «falta 0» antes de cobrar, y el «Gracias» decía $0.00 a quien dejó $10 de propina. */
    @Test fun `D20 una mesa en cero que solo deja propina dice lo que se pago`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm, semilla = 0, detalle = cuenta(total = 0, falta = 0))
        runCurrent()
        vm.submitTip(1_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }
        vm.confirmCashPreset(1_000)
        runCurrent()

        val gracias = pantallaDelCliente.content.value as CustomerContent.Done
        assertEquals(1_000 to null, gracias.totalCents to gracias.ultimoPagoCents)
        assertFalse(requireNotNull(vm.estadoDeLaCuenta.value).cobradaCompleta)
    }

    @Test fun `P1 no consulta sellos ni imprime hasta el ultimo saldo confirmado`() = runTest {
        val vm = modelo(pideRevision = true, pidePropina = true)
        abrir(vm, apertura = "parte-1", cliente = "cliente")
        runCurrent()
        vm.submitTip(0)
        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            if (arg<Int>(1) == 40_000) {
                Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
            } else {
                Result.success(OrderRepository.CashPayResult("p-2", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
            }
        }
        coEvery { ordenes.consultarSelloDeLaVenta(any()) } returns null
        val conAbono = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-1", 40_000)))
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(conAbono)

        vm.confirmCashPreset(40_000)
        runCurrent()

        assertFalse(vm.state.value is PaymentFlowState.Success)
        assertFalse(pantallaDelCliente.content.value is CustomerContent.Done)
        val completion = requireNotNull(vm.consumeCompletion())
        assertEquals("orden-1", completion.orderId)
        assertEquals(60_000, completion.remainingBalanceCents)
        assertEquals(true, completion.saldoConfirmado)
        assertNull(vm.consumeCompletion())
        coVerify(exactly = 0) { ordenes.consultarSelloDeLaVenta(any()) }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        // Simular sólo la nueva apertura que hace la Mesa. TableSiguienteParteTest cubre
        // el salto automático, la continuidad al girar y el cheque que lo recibe.
        abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "parte-2", continuacion = true, cliente = "cliente")
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID",
                pagos = listOf(abono("p-1", 40_000), abono("p-2", 60_000))))

        vm.confirmCashPreset(60_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        assertEquals("p-2", (vm.state.value as PaymentFlowState.Success).paymentId)
        assertTrue(pantallaDelCliente.content.value is CustomerContent.Done)
        coVerify(exactly = 0) { ordenes.consultarSelloDeLaVenta("p-1") }
        coVerify(exactly = 1) { ordenes.consultarSelloDeLaVenta("p-2") }
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 60_000, "staff-1", 0, "CUSTOMAMOUNT", any(),
                null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals(listOf(40_000, 60_000), reservas.values.map { it.amountCents })
        assertTrue(reservas.values.all { it.syncStatus == "SYNCED" })
    }

    @Test fun `P1 el ultimo efectivo en cola no muestra la cuenta pagada ni reintenta el cobro`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000))
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            assertEquals("EN_VUELO", reservas.getValue(arg<String>(5)).syncStatus)
            conectado.value = false
            Result.failure(IOException("se perdió la respuesta del pago"))
        }

        vm.confirmCashPreset(60_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        assertNull(vm.avisoPagoMixto.value)
        assertEquals("PENDING", reservas.values.single().syncStatus)
        vm.salirDeLaLecturaMixta()
        val completion = requireNotNull(vm.consumirSalida())
        assertEquals(false, completion.saldoConfirmado)
        assertEquals(0, completion.remainingBalanceCents)
        assertEquals(reservas.values.single().id, completion.parteEnCola)
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        coVerify(exactly = 0) { ordenes.consultarSelloDeLaVenta(any()) }
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `COLA al confirmar el ultimo pago relee la misma cuenta y muestra un solo recibo`() = runTest {
        val vm = modelo()
        val estadoCola = prepararUltimoEfectivoEnCola(vm)
        val yaCobrada = cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(
            abono("p-primero", 20_000), abono("p-siguiente", 80_000),
        ))
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(yaCobrada)
        // El acuse no incluyó id. Los pagos del GET tampoco demuestran cuál fue el de esta caja.
        val fila = reservas.values.single()
        reservas[fila.id] = fila.copy(syncStatus = "SYNCED")

        servidor.value = true
        estadoCola.value = "SYNCED"
        runCurrent()

        val exito = vm.state.value as PaymentFlowState.Success
        assertFalse(exito.isQueued)
        assertNull(exito.paymentId)
        val cierre = requireNotNull(vm.consumeCompletion())
        assertEquals("orden-1", cierre.orderId)
        assertEquals(0, cierre.remainingBalanceCents)
        assertEquals(true, cierre.saldoConfirmado)
        assertNull(cierre.parteEnCola)
        assertNull(vm.consumeCompletion())
        assertEquals(0, estadoCola.subscriptionCount.value)
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `COLA permite continuar si la cuenta sincronizada conserva deuda confirmada`() = runTest {
        val vm = modelo()
        val estadoCola = prepararUltimoEfectivoEnCola(vm)
        val fila = reservas.values.single()
        reservas[fila.id] = fila.copy(syncStatus = "SYNCED")
        publicarSaldoTrasCobro(90_000, 10_000, listOf(abono("p-registrado", 90_000)))

        servidor.value = true
        estadoCola.value = "SYNCED"
        runCurrent()

        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CONTINUAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        assertEquals(10_000, vm.estadoDeLaCuenta.value?.faltaCents)
        val abono = requireNotNull(vm.consumeCompletion())
        assertEquals(true, abono.saldoConfirmado)
        assertEquals(10_000, abono.remainingBalanceCents)
        assertNull(abono.parteEnCola)
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
    }

    @Test fun `COLA al salir deja de escuchar y una confirmacion vieja no modifica otra mesa`() = runTest {
        val vm = modelo()
        val estadoCola = prepararUltimoEfectivoEnCola(vm)
        assertEquals(1, estadoCola.subscriptionCount.value)

        vm.salirDeLaLecturaMixta()
        runCurrent()
        assertTrue(vm.debeSalir.value)
        assertEquals(0, estadoCola.subscriptionCount.value)
        assertTrue(vm.consumirSalida()?.parteEnCola != null)

        servidor.value = true
        abrir(vm, semilla = 35_000, detalle = cuenta(total = 35_000, falta = 35_000),
            apertura = "otra-mesa", orderId = "orden-2")
        runCurrent()
        estadoCola.value = "SYNCED"
        runCurrent()

        assertEquals(PaymentFlowState.SelectingPaymentMethod(35_000), vm.state.value)
        coVerify(exactly = 1) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
    }

    @Test fun `COLA avisa si no pudo sincronizar sin confirmar un rechazo de banco ni reenviar`() = runTest {
        val vm = modelo()
        val estadoCola = prepararUltimoEfectivoEnCola(vm)
        val fila = reservas.values.single()
        reservas[fila.id] = fila.copy(syncStatus = "FAILED", lastError = "Respuesta perdida")
        estadoCola.value = "FAILED"
        runCurrent()

        val estado = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals("No se pudo sincronizar este cobro. Revísalo en Pendientes.", estado.aviso)
        assertNull(vm.consumeCompletion())
        vm.retry()
        runCurrent()
        coVerify(exactly = 1) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
    }

    private fun TestScope.prepararUltimoEfectivoEnCola(vm: PaymentFlowViewModel): MutableStateFlow<String?> {
        val estadoCola = MutableStateFlow<String?>("PENDING")
        every { dao.observarEstado(any()) } returns estadoCola
        abrir(vm)
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            servidor.value = false
            Result.failure(IOException("se perdió la respuesta del pago"))
        }
        vm.elegirEfectivoExactoMixto(100_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        assertEquals("PENDING", reservas.values.single().syncStatus)
        return estadoCola
    }

    @Test fun `P1 un acuse de efectivo no habilita avanzar antes de soltar la reserva del flujo`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()

        val roomPuedeTerminar = CompletableDeferred<Unit>()
        val roomEmpezo = CompletableDeferred<String>()
        coEvery { dao.borrarSiEnVuelo(any()) } coAnswers {
            val llave = firstArg<String>()
            roomEmpezo.complete(llave)
            roomPuedeTerminar.await()
            0 // El SQL de Q15 (AND 0) conserva la captura conciliada.
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(abono("p-1", 100_000))))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }

        try {
            vm.confirmCashPreset(100_000)
            vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
            runCurrent()

            assertTrue(roomEmpezo.isCompleted)
            assertEquals("SYNCED", reservas.getValue(roomEmpezo.await()).syncStatus)
            assertTrue(roomEmpezo.await() in efectivo.salesNoticeReservedIds())
            assertFalse(vm.state.value is PaymentFlowState.Success)
            assertNull(vm.consumeCompletion())

            roomPuedeTerminar.complete(Unit)
            runCurrent()

            assertEquals("SYNCED", reservas.values.single().syncStatus)
            assertTrue(efectivo.salesNoticeReservedIds().isEmpty())
            assertEquals(true, vm.consumeCompletion()?.saldoConfirmado)
            coVerify(exactly = 1) { dao.borrarSiEnVuelo(any()) }
            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
        } finally {
            roomPuedeTerminar.complete(Unit)
            runCurrent()
        }
    }

    @Test fun `P1 una cuenta reembolsada en cero despues del abono no confirma otro cobro ni liquida la mesa`() = runTest {
        comprobarCierreTrasAbono(cuenta(pagado = 40_000, falta = 0, estado = "REFUNDED"))
    }

    @Test fun `P1 una cuenta cancelada con saldo despues del abono no habilita la parte siguiente`() = runTest {
        comprobarCierreTrasAbono(cuenta(pagado = 40_000, falta = 60_000).copy(status = "CANCELLED"))
    }

    private fun TestScope.comprobarCierreTrasAbono(cierre: OrderDetail) {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cierre)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
        }

        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        vm.confirmCashPreset(40_000)
        runCurrent()

        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        assertFalse(vm.state.value is PaymentFlowState.Success)
        assertFalse(vm.consumeCompletion()?.saldoConfirmado == true)
        assertEquals(RepartoDeParte.MontoInvalido, vm.fijarMontoDeLaParte(60_000, true, true))
        vm.confirmCashPreset(60_000)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        assertEquals("SYNCED", reservas.values.single().syncStatus)
    }

    @Test fun `P1 dos fallos identicos del primer GET de mesa vencen los toques de la lectura anterior`() = runTest {
        val vm = modelo()
        val apertura = "primer-get"
        abrir(vm, apertura = apertura, obtenerDetalle = { Result.failure(IOException("sin respuesta")) })
        runCurrent()

        val primera = vm.state.value
        fun sigueLaPrimera(): Boolean = vm.esElCobroEnCurso(apertura) && vm.state.value === primera
        val reintentarPrimera = { if (sigueLaPrimera()) vm.retry() }
        val salirDePrimera = { if (sigueLaPrimera()) vm.salirDeLaLecturaMixta() }
        reintentarPrimera()
        runCurrent()

        val segunda = vm.state.value
        assertFalse("Compose debe recibir otro fallo aunque su texto y acciones sean iguales", primera == segunda)
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (primera as PaymentFlowState.LeyendoLaCuenta).paso)
        assertEquals(primera.paso, (segunda as PaymentFlowState.LeyendoLaCuenta).paso)
        assertEquals(primera.aviso, segunda.aviso)

        reintentarPrimera()
        salirDePrimera()
        runCurrent()
        assertTrue(vm.state.value === segunda)
        assertFalse(vm.debeSalir.value)
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
    }

    @Test fun `P1 dos lecturas fallidas con el mismo mensaje conservan acciones vigentes distintas`() = runTest {
        val vm = modelo()
        abrir(vm, continuacion = true, obtenerDetalle = { Result.failure(IOException("sin respuesta")) })
        runCurrent()
        val anterior = vm.state.value as PaymentFlowState.LeyendoLaCuenta

        vm.retry()
        runCurrent()
        val actual = vm.state.value as PaymentFlowState.LeyendoLaCuenta

        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, anterior.paso)
        assertEquals(anterior.paso, actual.paso)
        assertEquals(anterior.aviso, actual.aviso)
        assertFalse("Compose debe recibir otra lectura aunque el paso y el aviso se vean iguales", anterior == actual)
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
    }

    @Test fun `P1 una apertura de continuacion sin red exige su GET antes de volver a cobrar`() = runTest {
        val vm = modelo(pideRevision = true, pidePropina = true)
        conectado.value = false
        abrir(vm, semilla = 60_000, continuacion = true, obtenerDetalle = { Result.failure(IOException("sin red")) })
        runCurrent()

        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        vm.confirmCashPreset(60_000)
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertTrue(reservas.isEmpty())

        conectado.value = true
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 75_000, falta = 25_000))
        vm.retry()
        runCurrent()
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        assertEquals(PaymentFlowState.SelectingPaymentMethod(25_000), vm.state.value)
    }

    // El fake entrega la llave en la misma costura que usa el servicio antes del POST.
    private fun seguirLlavesDeTerminal(): (String) -> Unit {
        var antesDeEnviar: ((String) -> Boolean)? = null
        every { terminal.antesDelProximoEnvio = any() } answers { antesDeEnviar = firstArg() }
        return { solicitud ->
            antesDeEnviar?.let { assertTrue(it(solicitud)) }
            antesDeEnviar = null
        }
    }

    @Test fun `P1 Cancelar desde el selector no toma la solicitud tardia de otra mesa`() = runTest {
        comprobarCancelarConResultadoTardio(mismaOrden = false)
    }

    @Test fun `P1 Cancelar desde el selector no toma la solicitud tardia de otra parte de la misma mesa`() = runTest {
        comprobarCancelarConResultadoTardio(mismaOrden = true)
    }

    private fun TestScope.comprobarCancelarConResultadoTardio(mismaOrden: Boolean) {
        val vm = modelo()
        val entregarLlave = seguirLlavesDeTerminal()
        val solicitudVieja = "solicitud-vieja"
        val pagoViejo = "p-viejo"
        val solicitudNueva = "solicitud-nueva"
        val ordenVieja = if (mismaOrden) "orden-1" else "orden-2"
        val respuestaVieja = CompletableDeferred<TerminalPaymentResult>()
        every { terminal.contextoDe(solicitudVieja) } returns
            ContextoDeCobro(solicitudVieja, "venue-1", "terminal-1", ordenVieja, 40_000, 0)
        every { terminal.contextoDe(solicitudNueva) } returns
            ContextoDeCobro(solicitudNueva, "venue-1", "terminal-1", "orden-1", 20_000, 0)
        every { terminal.aplicarDesenlaceTardio(solicitudVieja, any(), any()) } returns true
        every { cancelacion.registrar(any()) } returns true
        every { cancelacion.estado(solicitudVieja) } returns MutableStateFlow(null)
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            if (arg<Int>(1) == 40_000) {
                entregarLlave(solicitudVieja)
                respuestaVieja.await()
            } else {
                assertEquals(20_000, arg<Int>(1))
                entregarLlave(solicitudNueva)
                TerminalPaymentResult.Error("La tarjeta fue rechazada", requestId = solicitudNueva)
            }
        }

        try {
            abrir(vm, apertura = "anterior", orderId = ordenVieja)
            runCurrent()
            vm.fijarMontoDeLaParte(40_000, true, false)
            vm.selectPaymentMethod(PaymentMethod.CARD)
            vm.selectTerminalAndPay("terminal-1")
            runCurrent()
            assertTrue(vm.state.value is PaymentFlowState.SentToTerminal)
            vm.salirDejandoPendiente()
            vm.consumirSalida()
            every { cancelacion.desenlaceConocido(solicitudVieja) } returns DesenlaceDeCancelacion.SeCobro(pagoViejo)

            val saldo = if (mismaOrden) 60_000 else 100_000
            val detalle = if (mismaOrden) cuenta(pagado = 40_000, falta = saldo, pagos = listOf(
                abono(pagoViejo, 40_000).copy(method = "CREDIT_CARD"),
            )) else cuenta()
            abrir(vm, semilla = saldo, detalle = detalle, apertura = "nueva")
            runCurrent()
            assertEquals(saldo, vm.estadoDeLaCuenta.value?.faltaCents)
            vm.fijarMontoDeLaParte(20_000, true, false)
            vm.selectPaymentMethod(PaymentMethod.CARD)
            vm.selectTerminalAndPay("terminal-1")
            runCurrent()
            assertTrue(vm.state.value is PaymentFlowState.Error)
            vm.volverAMetodosTrasRechazoMixto()
            vm.selectPaymentMethod(PaymentMethod.CARD)
            runCurrent()
            assertTrue(vm.state.value is PaymentFlowState.SelectingTerminal)

            respuestaVieja.complete(TerminalPaymentResult.Success(paymentId = pagoViejo, requestId = solicitudVieja))
            runCurrent()
            verify(exactly = 1) {
                terminal.aplicarDesenlaceTardio(solicitudVieja, CardChargeOutcome.Charged(pagoViejo), aunSiFueDeclarado = true)
            }
            assertTrue(vm.state.value is PaymentFlowState.SelectingTerminal)

            vm.cancelarVenta()
            runCurrent()
            verify(exactly = 0) { cancelacion.registrar(any()) }
            verify(exactly = 0) { terminal.marcarCancelacionPedida(any()) }
            assertTrue(vm.debeSalir.value)
            assertNull(vm.consumeCompletion())
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        } finally {
            respuestaVieja.complete(TerminalPaymentResult.Undetermined("limpiar prueba", solicitudVieja))
            runCurrent()
        }
    }

    @Test fun `P1 si la tarjeta cobra al cancelar conserva la parte y relee el saldo`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()

        val solicitud = "solicitud-1"
        val pago = "p-tarjeta"
        val entregarLlave = seguirLlavesDeTerminal()
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 40_000, 0)
        val cancelacionEnCurso = MutableStateFlow<EstadoDeCancelacion?>(null)
        every { cancelacion.registrar(any()) } returns true
        every { cancelacion.estado(solicitud) } returns cancelacionEnCurso
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            entregarLlave(solicitud)
            TerminalPaymentResult.Undetermined("Sin respuesta", solicitud)
        }
        coEvery { terminal.resolveOutcome(solicitud, false, false) } returns
            TerminalPaymentResult.Success(paymentId = pago, requestId = solicitud)

        vm.fijarMontoDeLaParte(40_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        assertTrue(vm.state.value is PaymentFlowState.Undetermined)
        vm.cancelarVenta()
        runCurrent()
        assertTrue(vm.state.value is PaymentFlowState.CancelandoCobro)

        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(
            pagado = 40_000, falta = 60_000, pagos = listOf(abono(pago, 40_000).copy(method = "CREDIT_CARD")),
        ))
        cancelacionEnCurso.value = EstadoDeCancelacion.SeCobro(pago)
        runCurrent()

        val lectura = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CONTINUAR, lectura.paso)
        assertEquals("El cobro sí se realizó", lectura.aviso)
        assertEquals(60_000, vm.consumeCompletion()?.remainingBalanceCents)
        assertNull(vm.consumeCompletion())
        verify(exactly = 1) { cancelacion.cobroAplicado(solicitud) }
        verify(exactly = 1) { terminal.adoptarCobro(solicitud) } // hz:83064746:D5: sin copia guardada lo aplica y suelta (r5 #8)
        verify(exactly = 1) {
            cancelacion.registrar(match { it.requestId == solicitud && it.orderId == "orden-1" && !it.borrarOrden })
        }
        coVerify(exactly = 1) { terminal.resolveOutcome(solicitud, false, false) }
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P1 la tarjeta ya enviada conserva su ruta si se corta la red en vuelo`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val respuesta = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            respuesta.await()
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.failure(IOException("sin conexión"))

        try {
            vm.fijarMontoDeLaParte(40_000, true, false)
            vm.selectPaymentMethod(PaymentMethod.CARD)
            vm.selectTerminalAndPay("terminal-1")
            runCurrent()
            assertTrue(vm.state.value is PaymentFlowState.SentToTerminal)
            conectado.value = false
            respuesta.complete(TerminalPaymentResult.Success(paymentId = "p-tarjeta", requestId = "solicitud-1"))
            runCurrent()

            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
            assertNull(vm.consumeCompletion())
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }

            conectado.value = true
            coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(
                pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-tarjeta", 40_000).copy(method = "CREDIT_CARD")),
            ))
            vm.retry()
            runCurrent()

            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CONTINUAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
            assertEquals(60_000, vm.consumeCompletion()?.remainingBalanceCents)
            assertNull(vm.consumeCompletion())
            coVerify(exactly = 1) {
                terminal.sendPaymentToTerminal("terminal-1", 40_000, 0, null, "orden-1", "staff-1",
                    any(), any(), null, 100_000)
            }
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        } finally {
            respuesta.complete(TerminalPaymentResult.Undetermined("limpiar prueba", "solicitud-1"))
            runCurrent()
        }
    }

    @Test fun `P1 una tarjeta aprobada solo cierra cuando el GET confirma el resto pagado por otra caja`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val lectura = CompletableDeferred<Result<OrderDetail>>()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { lectura.await() }
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = "p-tarjeta", requestId = "solicitud-1", cardLastFour = "4821")

        try {
            vm.fijarMontoDeLaParte(40_000, true, false)
            vm.selectPaymentMethod(PaymentMethod.CARD)
            vm.selectTerminalAndPay("terminal-1")
            runCurrent()

            assertTrue(vm.state.value is PaymentFlowState.LeyendoLaCuenta)
            assertNull(vm.consumeCompletion())
            lectura.complete(Result.success(cuenta(pagado = 100_000, falta = 1, estado = "PAID", pagos = listOf(
                abono("p-tarjeta", 40_000).copy(method = "CREDIT_CARD"),
                abono("otra-caja", 60_000).copy(method = "CREDIT_CARD"),
            ))))
            runCurrent()

            assertTrue(vm.state.value is PaymentFlowState.Success)
            assertEquals(0, vm.consumeCompletion()?.remainingBalanceCents)
            assertEquals(listOf("Tarjeta ····4821", "Tarjeta"), vm.estadoDeLaCuenta.value?.pagos?.map { it.etiqueta })
            coVerify(exactly = 1) {
                terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
        } finally {
            lectura.complete(Result.failure(IOException("limpiar prueba")))
            runCurrent()
        }
    }

    @Test fun `P1 un abono con vale fisico abre el cajon y deja el recibo para el final`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val integrada = mockk<SavedPrinter> { every { autoOpenCashDrawer } returns true }
        every { impresora.getDefaultPrinter(PrinterRole.RECEIPT) } returns integrada
        val vale = TenderTypeOption("vale", 1, "Vale de prueba", false, "OTHER", false, "MORE", 0, opensCashDrawer = true)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-vale", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-vale", 40_000).copy(method = "OTHER"))))

        vm.fijarMontoDeLaParte(40_000, false, false)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        runCurrent()

        coVerify(exactly = 1) { impresora.openCashDrawer(integrada) }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        assertEquals("Vale de prueba", vm.estadoDeLaCuenta.value?.pagos?.single()?.etiqueta)
    }

    @Test fun `P1 propina despues de pagar efectivo usa la base del servidor`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "parte-1")
        runCurrent()
        val conAbono = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-efectivo", 40_000)))
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(conAbono)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-efectivo", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
        }
        vm.confirmCashPreset(40_000)
        runCurrent()

        val completion = requireNotNull(vm.consumeCompletion())
        assertEquals(true, completion.saldoConfirmado)
        assertEquals(60_000, completion.remainingBalanceCents)
        abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "parte-2", continuacion = true)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        vm.abrirPropinaDesdeElCobro()
        assertEquals(60_000, (vm.state.value as? PaymentFlowState.CollectingTip)?.amount)
        assertEquals(100_000, vm.currentTipPercentageBaseCents())
        vm.submitTip(10_000)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(70_000), vm.state.value)
        assertEquals(10_000, vm.buildPaymentContext().tipCents)
    }

    private fun abonoConPropina(base: Int) =
        abono("p-tarjeta", base).copy(method = "CREDIT_CARD", tipAmount = 100.0)

    @Test fun `P1 la propina nueva viaja completa por tarjeta para cerrar lo que queda`() = runTest {
        val vm = modelo(pidePropina = true)
        val efectivo = abono("p-efectivo", 40_000)
        var detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(efectivo))
        abrir(vm, semilla = 60_000, apertura = "parte-2", obtenerDetalle = { Result.success(detalle) })
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(10_000)
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            detalle = cuenta(total = 110_000, pagado = 110_000, falta = 0, propina = 10_000, estado = "PAID",
                pagos = listOf(efectivo, abonoConPropina(60_000)))
            TerminalPaymentResult.Success(paymentId = "p-tarjeta", requestId = "solicitud-1")
        }

        vm.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        vm.selectTerminalAndPay("terminal-1")
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 60_000, 10_000, null, "orden-1", "staff-1",
                any(), any(), null, 60_000)
        }
        assertEquals(0, vm.consumeCompletion()?.remainingBalanceCents)
        assertTrue(vm.state.value is PaymentFlowState.Success)
        assertEquals(0, vm.estadoDeLaCuenta.value?.faltaCents)
        assertEquals(10_000, vm.estadoDeLaCuenta.value?.propinaPagadaCents)
        assertTrue(vm.estadoDeLaCuenta.value?.pagada == true)
    }

    @Test fun `P1 la propina viaja una vez y no se suma otra vez tras releer un abono`() = runTest {
        val vm = modelo()
        val efectivo = abono("p-efectivo", 40_000)
        var detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(efectivo))
        abrir(vm, semilla = 60_000, apertura = "parte-2", obtenerDetalle = { Result.success(detalle) })
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        vm.submitTip(10_000)
        assertEquals(RepartoDeParte.Ok(25_000, 10_000, 0), vm.fijarMontoDeLaParte(35_000, true, false))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            detalle = cuenta(total = 110_000, pagado = 75_000, falta = 35_000, propina = 10_000,
                pagos = listOf(efectivo, abonoConPropina(25_000)))
            TerminalPaymentResult.Success(paymentId = "p-tarjeta", requestId = "solicitud-1")
        }

        vm.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()

        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 25_000, 10_000, null, "orden-1", "staff-1",
                any(), any(), null, 60_000)
        }
        val completion = requireNotNull(vm.consumeCompletion())
        assertEquals(true, completion.saldoConfirmado)
        assertEquals(35_000, completion.remainingBalanceCents)
        abrir(vm, semilla = 35_000, detalle = detalle, apertura = "parte-3", continuacion = true)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(35_000), vm.state.value)
        assertEquals(0, vm.buildPaymentContext().tipCents)
        assertEquals(10_000, vm.estadoDeLaCuenta.value?.propinaPagadaCents)
        assertEquals(listOf(0, 10_000), vm.estadoDeLaCuenta.value?.pagos?.map { it.propinaCents })
    }

    @Test fun `P1 se puede abrir propina a mano si otra caja ya cobro incluyendo su propina`() = runTest {
        val vm = modelo(pideRevision = true, pidePropina = true)
        val pagoDeOtraCaja = abono("otra-caja", 40_000).copy(tipAmount = 100.0)
        abrir(vm, semilla = 60_050, detalle = cuenta(total = 110_000, pagado = 50_000, falta = 60_000,
            propina = 10_000, pagos = listOf(pagoDeOtraCaja)))
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        vm.abrirPropinaDesdeElCobro()
        assertEquals(60_000, (vm.state.value as? PaymentFlowState.CollectingTip)?.amount)
        // hz:2ff61ccf:D3: quien pagó $400 ya dejó SU propina; el % de quien sigue es de sus $600.
        assertEquals(60_000, vm.currentTipPercentageBaseCents())
        vm.submitTip(5_000)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(65_000), vm.state.value)
        assertEquals(5_000, vm.buildPaymentContext().tipCents)
    }

    // hz:2ff61ccf:D3: mesa de $1,000; la primera persona paga $300 en «Dividir importe» y no deja propina.
    private fun TestScope.cobrarUnaParteAlDividir(vm: PaymentFlowViewModel) {
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 70_000, orderPaymentStatus = "PARTIAL"))
        }
        abrir(vm, split = "CUSTOMAMOUNT", desdeMesa = false, apertura = "persona-1")
        runCurrent()
        vm.confirmCashPreset(30_000)
        runCurrent()
        assertEquals(70_000, requireNotNull(vm.consumeCompletion()).remainingBalanceCents)
    }

    @Test fun `P1 al dividir el porcentaje de la siguiente persona es de su parte, en la caja y en la pantalla del cliente`() = runTest {
        cobrarUnaParteAlDividir(modelo())
        val vm = modelo() // Salió de la mesa y volvió: la pantalla del cobro es otra.
        abrir(vm, semilla = 70_000, detalle = cuenta(pagado = 30_000, falta = 70_000, pagos = listOf(abono("p-1", 30_000))),
            apertura = "persona-2")
        runCurrent()
        vm.abrirPropinaDesdeElCobro()
        runCurrent()
        assertEquals(70_000, vm.currentTipPercentageBaseCents())
        val cliente = pantallaDelCliente.content.value as CustomerContent.Tip
        assertEquals(cliente.options.map { tipCentsForPercent(70_000, it.percent) }, cliente.options.map { it.tipCents })
    }

    @Test fun `P1 la ultima persona que paga en dos formas conserva el porcentaje de toda su parte`() = runTest {
        cobrarUnaParteAlDividir(modelo())
        val vm = modelo()
        abrir(vm, semilla = 70_000, detalle = cuenta(pagado = 30_000, falta = 70_000, pagos = listOf(abono("p-1", 30_000))), apertura = "persona-2")
        runCurrent()
        val conSuPrimeraForma = cuenta(pagado = 80_000, falta = 20_000, pagos = listOf(abono("p-2", 50_000), abono("p-1", 30_000)))
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(conSuPrimeraForma)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-2", null, remainingBalanceCents = 20_000, orderPaymentStatus = "PARTIAL"))
        }
        vm.confirmCashPreset(50_000)
        runCurrent()
        requireNotNull(vm.consumeCompletion())
        abrir(vm, semilla = 20_000, detalle = conSuPrimeraForma, apertura = "persona-2b", continuacion = true)
        runCurrent()
        assertEquals(70_000, vm.currentTipPercentageBaseCents())
    }

    // Auditoría r1: así llega el efectivo de una parte de «Dividir importe» que subió por la cola, y lo que cobró otra tableta.
    @Test fun `P1 lo que este aparato no cobró desde Pagar es de otra persona, traiga el pago lo que traiga`() = runTest {
        val casos = mapOf(
            "un pago con un id que aquí nadie anotó" to cuenta(pagado = 30_000, falta = 70_000, pagos = listOf(abono("p-sin-anotar", 30_000))),
            "un anticipo que el SERVIDOR no enlista" to cuenta(pagado = 30_000, falta = 70_000),
        )
        for ((caso, detalle) in casos) {
            val vm = modelo()
            abrir(vm, semilla = 70_000, detalle = detalle)
            runCurrent()
            assertEquals(caso, 70_000, vm.currentTipPercentageBaseCents())
        }
    }

    @Test fun `P1 al dividir, la parte pagada con tarjeta de regalo es de otra persona`() = runTest {
        val saldo = prepararSaldoDeRegalo()
        coEvery { saldo.cobrar(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns DesenlaceDeCobro.Cobrado(
            com.avoqado.pos.giftcards.data.CobroConSaldo("p-regalo", "orden-1", "M-1", amount = 300.0, tipAmount = 0.0,
                redeemed = emptyList(), orderRemaining = 700.0, orderPaymentStatus = "PARTIAL", receiptAccessKey = null, receiptUrl = null),
        )
        val primera = modeloConSaldoDeRegalo(saldo, LecturaDeLaMaquina())
        abrir(primera, split = "CUSTOMAMOUNT", apertura = "persona-1")
        runCurrent()
        assertTrue(primera.cobrarConSaldo(tarjetaDeRegalo(), 30_000) is DesenlaceDeCobro.Cobrado)

        val vm = modelo()
        abrir(vm, semilla = 70_000, detalle = cuenta(pagado = 30_000, falta = 70_000, pagos = listOf(abono("p-regalo", 30_000))), apertura = "persona-2")
        runCurrent()
        assertEquals(70_000, vm.currentTipPercentageBaseCents())
    }

    // Auditoría r1 #6: $300 devueltos a la primera persona; otra paga la cuenta entera en dos formas y ya dio $500.
    @Test fun `P1 lo que se le devolvio a otra persona no le quita al porcentaje de quien paga la cuenta entera`() = runTest {
        sesion.pagosDeLaMismaPersona = setOf("p-2")
        val vm = modelo()
        abrir(vm, semilla = 50_000, detalle = cuenta(pagado = 50_000, falta = 50_000, pagos = listOf(abono("p-2", 50_000), abono("p-1", 30_000))))
        runCurrent()
        assertEquals(100_000, vm.currentTipPercentageBaseCents())
    }

    @Test fun `P1 vales con propina puesta avisan y no cobran`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)))
        runCurrent()

        assertEquals(10_000, vm.avisoDePropina.value?.propinaCents)
        assertEquals("Esta forma de pago no lleva propina", vm.avisoDePropina.value?.titulo)
        vm.confirmCashPreset(110_000)
        runCurrent()
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        vm.elegirOtraForma()
        assertNull(vm.avisoDePropina.value)
        assertEquals(10_000, vm.buildPaymentContext().tipCents)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(110_000), vm.state.value)
    }

    /** D27: una cuenta que no se reparte (sin el reparto de mesa) cobra como Cobrar: ahí no sale [PaymentFlowViewModel.avisoDePropina]. */
    @Test fun `P1 D27 en una cuenta sin reparto, un vale con propina no registra ni la borra hasta confirmar`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm, desdeMesa = false)
        runCurrent()
        vm.submitTip(10_000)
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        runCurrent()

        assertNull("el aviso es de la pantalla, no el de la mesa", vm.avisoDePropina.value)
        assertEquals(10_000, vm.buildPaymentContext().tipCents)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(110_000), vm.state.value)
        assertTrue(reservas.isEmpty())

        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale, sinPropina = true))
        runCurrent()
        assertEquals(0, vm.buildPaymentContext().tipCents)
        assertTrue("${vm.state.value}", vm.state.value !is PaymentFlowState.SelectingPaymentMethod)
    }

    @Test fun `P1 quitar la propina cobra la parte por el mismo vale una sola vez`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm, semilla = 25_000, detalle = cuenta(total = 25_000, falta = 25_000))
        runCurrent()
        vm.submitTip(10_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-vale", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 25_000,
            pagado = 25_000, falta = 0, estado = "PAID", pagos = listOf(abono("p-vale", 25_000).copy(method = "OTHER"))))
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        vm.quitarPropina()
        vm.quitarPropina()
        val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
        assertEquals(25_000, ultimo.montoCents)
        assertEquals("Vale", ultimo.etiqueta)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        vm.finalizarUltimoPago(ultimo)
        runCurrent()

        assertNull(vm.avisoDePropina.value)
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 25_000, "staff-1", 0, "CUSTOMAMOUNT",
                any(), null, vale, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals("p-vale", (vm.state.value as? PaymentFlowState.Success)?.paymentId)
    }

    @Test fun `P1 un importe positivo que no cubre la propina avisa antes de cobrar`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        vm.confirmCashCustom(5_000)
        runCurrent()

        assertEquals("Este monto no cubre la propina", vm.avisoDePropina.value?.titulo)
        assertEquals(10_000, vm.avisoDePropina.value?.propinaCents)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
    }

    @Test fun `P1 efectivo de Windows no cobra detras de la hoja de propina`() = runTest {
        comprobarQueLaEdicionInvalidaElToqueDeWindows { confirmCashPreset(40_000) }
    }

    @Test fun `P1 medio manual de Windows no registra lo tocado antes de editar propina`() = runTest {
        val vale = TenderTypeOption("vale-con-propina", 2, "Vale con propina", false, "OTHER", true, "MORE", 0)
        comprobarQueLaEdicionInvalidaElToqueDeWindows(terminarEdicion = true) {
            confirmManualChoice(ManualPaymentChoice.Tender(vale))
        }
    }

    @Test fun `P1 tarjeta de Windows no abre terminales detras de la hoja de propina`() = runTest {
        comprobarQueLaEdicionInvalidaElToqueDeWindows(maquinaActiva = true) {
            selectPaymentMethod(PaymentMethod.CARD)
        }
    }

    private fun TestScope.comprobarQueLaEdicionInvalidaElToqueDeWindows(
        maquinaActiva: Boolean = false,
        terminarEdicion: Boolean = false,
        tocarMedio: PaymentFlowViewModel.() -> Unit,
    ) {
        val lectura = LecturaDeLaMaquina(activa = maquinaActiva)
        val vm = modelo(maquinaDeEfectivo = lectura.maquina)
        abrir(vm, apertura = "parte-1")
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } returns
            Result.failure(IllegalStateException("El toque anterior no debía llegar al pay"))

        try {
            lectura.pausar()
            vm.tocarMedio()
            runCurrent()
            assertTrue("el toque está suspendido en la lectura del disco", lectura.empezo)
            vm.abrirPropinaDesdeElCobro()
            assertEquals(PaymentFlowState.CollectingTip(100_000), vm.state.value)
            val esperada = if (terminarEdicion) {
                vm.submitTip(10_000)
                PaymentFlowState.SelectingPaymentMethod(110_000)
            } else {
                PaymentFlowState.CollectingTip(100_000)
            }

            lectura.continuar()
            runCurrent()

            assertEquals(esperada, vm.state.value)
            assertTrue(reservas.isEmpty())
            coVerify(exactly = 0) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
            if (terminarEdicion) {
                coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
                    marcarConciliado(arg(5))
                    Result.success(OrderRepository.CashPayResult("p-actual", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
                }
                coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 110_000,
                    pagado = 110_000, falta = 0, propina = 10_000, estado = "PAID",
                    pagos = listOf(abono("p-actual", 100_000).copy(tipAmount = 100.0, method = "OTHER"))))

                vm.tocarMedio()
                runCurrent()
                val ultimo = requireNotNull(vm.ultimoPagoDeMesa)
                assertEquals(110_000, ultimo.montoCents)
                assertTrue(reservas.isEmpty())
                vm.finalizarUltimoPago(ultimo)
                runCurrent()

                coVerify(exactly = 1) {
                    ordenes.recordCashPayment("orden-1", 100_000, "staff-1", 10_000, "CUSTOMAMOUNT",
                        any(), null, match { it?.id == "vale-con-propina" }, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
                }
                assertEquals("p-actual", (vm.state.value as? PaymentFlowState.Success)?.paymentId)
            }
        } finally {
            lectura.continuar()
            runCurrent()
        }
    }

    @Test fun `P1 quitar propina de un billete conserva lo recibido y su cambio`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm, semilla = 25_000, detalle = cuenta(total = 25_000, falta = 25_000))
        runCurrent()
        vm.submitTip(30_000)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-efectivo", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 25_000,
            pagado = 25_000, falta = 0, estado = "PAID", pagos = listOf(abono("p-efectivo", 25_000))))

        vm.confirmCashPreset(27_000)
        assertEquals("Este monto no cubre la propina", vm.avisoDePropina.value?.titulo)
        assertTrue(reservas.isEmpty())
        vm.quitarPropina()
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 25_000, "staff-1", 0, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertEquals(2_000, (vm.state.value as? PaymentFlowState.Success)?.changeAmount)
    }

    @Test fun `P1 la X de un aviso anterior no cierra el aviso de otra forma`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        val primero = requireNotNull(vm.avisoDePropina.value)
        vm.elegirOtraForma(primero)
        vm.confirmCashPreset(5_000)
        val segundo = requireNotNull(vm.avisoDePropina.value)

        vm.elegirOtraForma(primero)

        assertTrue(segundo === vm.avisoDePropina.value)
        assertEquals(10_000, vm.buildPaymentContext().tipCents)
        assertTrue(reservas.isEmpty())
    }

    @Test fun `P1 cerrar el cobro de Windows invalida Quitar propina mientras espera disco`() = runTest {
        comprobarReanudacionDeQuitarPropinaTrasSalir(cerrarCobro = true)
    }

    @Test fun `P1 recrear la pantalla de Windows conserva el cobro elegido sin propina`() = runTest {
        comprobarReanudacionDeQuitarPropinaTrasSalir(cerrarCobro = false)
    }

    private suspend fun TestScope.comprobarReanudacionDeQuitarPropinaTrasSalir(cerrarCobro: Boolean) {
        val lectura = LecturaDeLaMaquina()
        val vm = modelo(pidePropina = true, maquinaDeEfectivo = lectura.maquina)
        abrir(vm, apertura = "parte-1")
        runCurrent()
        vm.submitTip(10_000)
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        runCurrent()
        val aviso = requireNotNull(vm.avisoDePropina.value)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-vale", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(
            pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(abono("p-vale", 100_000).copy(method = "OTHER"))))

        try {
            lectura.pausar()
            vm.quitarPropina(aviso)
            runCurrent()
            assertTrue("el toque está suspendido en la lectura del disco", lectura.empezo)
            assertTrue(reservas.isEmpty())
            if (cerrarCobro) {
                assertTrue(vm.descartarApartadosDeEstaVenta())
                vm.alSalirSinCobrar()
            } else {
                // D7 (hz:ca384958:D7): recrear la pantalla es «girar», no salir; salir de verdad anula los toques pendientes.
                vm.alSalirDeLaPantalla(gira = true)
            }

            lectura.continuar()
            runCurrent()

            if (cerrarCobro) {
                coVerify(exactly = 0) {
                    ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
                }
                assertTrue(reservas.isEmpty())
            } else {
                vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
                runCurrent()
                coVerify(exactly = 1) {
                    ordenes.recordCashPayment("orden-1", 100_000, "staff-1", 0, "CUSTOMAMOUNT",
                        any(), null, vale, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
                }
                assertEquals("p-vale", (vm.state.value as? PaymentFlowState.Success)?.paymentId)
            }
        } finally {
            lectura.continuar()
            runCurrent()
        }
    }

    @Test fun `P1 un toque de saldo de regalo esperando la maquina no hereda una propina nueva`() = runTest {
        val lectura = LecturaDeLaMaquina()
        val saldo = prepararSaldoDeRegalo()
        val vm = modeloConSaldoDeRegalo(saldo, lectura)
        abrir(vm, apertura = "parte-1")
        runCurrent()
        assertTrue(vm.conductaDeSaldo().habilitada)
        val tarjeta = tarjetaDeRegalo()
        lectura.pausar()
        val intento = async { vm.cobrarConSaldo(tarjeta, 30_000) }
        try {
            runCurrent()
            assertTrue("el toque está suspendido en la lectura de la máquina", lectura.empezo)
            vm.abrirPropinaDesdeElCobro()
            assertTrue(vm.state.value is PaymentFlowState.CollectingTip)
            vm.submitTip(10_000)
            assertEquals(10_000, vm.montoParaSaldo(tarjeta).propinaCents)

            lectura.continuar()
            runCurrent()
            assertTrue(intento.await() is DesenlaceDeCobro.NoSalio)
            coVerify(exactly = 0) { saldo.cobrar(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        } finally {
            lectura.continuar()
            runCurrent()
        }
    }

    @Test fun `P1 cerrar y reabrir la hoja de saldo con la misma tarjeta invalida el toque previo`() = runTest {
        val lectura = LecturaDeLaMaquina()
        val saldo = prepararSaldoDeRegalo()
        val vm = modeloConSaldoDeRegalo(saldo, lectura)
        abrir(vm, apertura = "parte-1")
        runCurrent()
        assertTrue(vm.abrirHojaDeSaldo())
        val tarjeta = tarjetaDeRegalo()
        val primeraHoja = Any()
        var hojaActual = primeraHoja
        lectura.pausar()
        val intento = async { vm.cobrarConSaldo(tarjeta, 30_000) { hojaActual === primeraHoja } }
        try {
            runCurrent()
            assertTrue(lectura.empezo)
            assertFalse(vm.procesandoSaldo.value)
            val segundaHoja = Any()
            hojaActual = segundaHoja
            lectura.continuar()
            runCurrent()

            assertTrue(intento.await() is DesenlaceDeCobro.NoSalio)
            coVerify(exactly = 0) { saldo.cobrar(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
            vm.cobrarConSaldo(tarjeta, 30_000) { hojaActual === segundaHoja }
            coVerify(exactly = 1) {
                saldo.cobrar("venue-1", "orden-1", tarjeta.prueba, 30_000, 0, null, null, false, false)
            }
        } finally {
            lectura.continuar()
            runCurrent()
        }
    }

    @Test fun `P1 el saldo de regalo conserva su cobro normal y no se mezcla con el abono de la mesa`() = runTest {
        val saldo = prepararSaldoDeRegalo()
        val vm = modeloConSaldoDeRegalo(saldo, LecturaDeLaMaquina())
        abrir(vm, apertura = "inicio")
        runCurrent()
        assertTrue(vm.abrirHojaDeSaldo())
        val efectivo = abono("p-cash", 40_000)
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(efectivo)),
            apertura = "resto", continuacion = true)
        runCurrent()

        val conducta = vm.conductaDeSaldo()
        assertTrue(conducta.visible)
        assertFalse(conducta.habilitada)
        assertTrue(conducta.motivo.orEmpty().contains("abonos"))
        assertFalse(vm.abrirHojaDeSaldo())
        assertTrue(vm.cobrarConSaldo(tarjetaDeRegalo(), 60_000) is DesenlaceDeCobro.NoSalio)
        coVerify(exactly = 0) { saldo.cobrar(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    private fun tarjetaDeRegalo() = TarjetaIdentificada(
        PruebaDeTarjeta.Codigo("regalo-de-prueba"),
        TarjetaConsultada("regalo-1", "1234", 2_000.0, "ACTIVE", usable = true),
    )

    private fun prepararSaldoDeRegalo(): CobroConSaldoCoordinator {
        every { storage.leerAjustesDeTarjetas("venue-1") } returns
            """{"enabled":true,"suggestedAmounts":[],"minAmount":1,"maxAmount":10000,"sale":{"sellable":true}}"""
        return mockk {
            every { cuentaTrabada(any()) } returns false
            coEvery { cobrar(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
                DesenlaceDeCobro.NoSalio("respuesta del fixture después del envío")
        }
    }

    private fun modeloConSaldoDeRegalo(saldo: CobroConSaldoCoordinator, lectura: LecturaDeLaMaquina) = modelo(
        maquinaDeEfectivo = lectura.maquina,
        cobroConSaldo = saldo,
        cobrosLocalesDeSaldo = mockk { coEvery { hayPendiente(any(), any(), any(), any()) } returns false },
        rolesDeSaldo = mockk {
            every { canReadGiftCards } returns true
            every { canRedeemGiftCards } returns true
            every { hasVenuePermission("orders:create") } returns true
        },
    )

    private class LecturaDeLaMaquina(activa: Boolean = false) {
        private var pendiente: CompletableDeferred<Boolean>? = null
        private var lecturasSinPausa = 0
        var empezo = false
            private set

        val maquina = mockk<MaquinaDeEfectivo>(relaxed = true) {
            every { activa() } returns activa
            every { tuvoMaquina() } returns true
            every { ahora } returns MutableStateFlow(LaMaquinaAhora())
            every { cobro } returns mockk {
                every { estado } returns MutableStateFlow<EstadoDelCobro>(EstadoDelCobro.Libre)
            }
            every { avisoDeSubida } returns MutableStateFlow(null)
            every { ticketsSinImprimir() } returns MutableStateFlow(0)
            coEvery { intentoDeLaVenta(any()) } returns null
            coEvery { ventaBloqueada(any()) } coAnswers {
                if (lecturasSinPausa > 0) {
                    lecturasSinPausa--
                    false
                } else pendiente?.let {
                    empezo = true
                    it.await()
                } ?: false
            }
        }

        fun pausar(tras: Int = 0) {
            lecturasSinPausa = tras
            empezo = false
            pendiente = CompletableDeferred()
        }

        fun continuar(bloqueada: Boolean = false) { pendiente?.complete(bloqueada) }
    }

    @Test fun `P1 toque tardio de efectivo tras cerrar Mesas no reserva ni registra en un POS sin maquina`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "parte-1")
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } returns
            Result.failure(IllegalStateException("El toque entregado tras la X no debía llegar al pay"))
        assertTrue(vm.descartarApartadosDeEstaVenta())
        vm.alSalirSinCobrar()

        vm.confirmCashPreset(40_000)
        runCurrent()

        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        }
        assertTrue(reservas.isEmpty())
    }

    @Test fun `P1 una reserva en vuelo confirma su dinero al cerrar la entrada de la Mesa`() = runTest {
        val vm = modelo()
        abrir(vm, apertura = "parte-1")
        runCurrent()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            respuesta.await()
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-efectivo", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(
            pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-efectivo", 40_000))))

        try {
            vm.confirmCashPreset(40_000)
            runCurrent()
            assertEquals("EN_VUELO", reservas.values.single().syncStatus)
            vm.cerrarEntradaDePagoMixto("parte-1")
            respuesta.complete(Unit)
            runCurrent()

            val completion = requireNotNull(vm.consumeCompletion())
            assertEquals(true, completion.saldoConfirmado)
            assertEquals(60_000, completion.remainingBalanceCents)
            coVerify(exactly = 1) {
                ordenes.recordCashPayment("orden-1", 40_000, "staff-1", 0, "CUSTOMAMOUNT",
                    any(), null, null, "venue-1", any(), any(), any(), any(), expectedRemainingCents = any())
            }
        } finally {
            respuesta.complete(Unit)
            runCurrent()
        }
    }

    @Test fun `P1 otro toque de efectivo en vuelo no cambia lo recibido del ticket`() = runTest {
        val vm = modelo()
        val anterior = abono("p-card", 40_000).copy(method = "CREDIT_CARD")
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(anterior)))
        runCurrent()
        val saldada = cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(anterior, abono("p-cash", 60_000)))
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(saldada)
        val postEnVuelo = CompletableDeferred<Unit>()
        val devolverElPost = CompletableDeferred<Unit>()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            postEnVuelo.complete(Unit)
            devolverElPost.await()
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-cash", null, recordedAmountCents = 60_000))
        }
        val impreso = slot<ReceiptData>()
        coEvery { impresora.autoPrintReceipt(capture(impreso)) } returns Unit

        try {
            vm.elegirEfectivoMixto(60_000)
            assertEquals(PaymentFlowState.CollectingCashAmount(60_000), vm.state.value)
            vm.confirmCashCustom(100_000)
            vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
            runCurrent()
            assertTrue("El primer POST sigue esperando su respuesta", postEnVuelo.isCompleted)
            vm.confirmCashPreset(60_000)
            devolverElPost.complete(Unit)
            runCurrent()

            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
            }
            val pago = impreso.captured.pagos?.single { it.etiqueta == "Efectivo" }
            assertEquals(60_000, pago?.montoCents)
            assertEquals(100_000, pago?.recibidoCents)
            assertEquals(40_000, pago?.cambioCents)
        } finally {
            devolverElPost.complete(Unit)
            runCurrent()
        }
    }

    @Test fun `P1 el recibo final toma todo el desglose de la lectura pagada y no el pago de efectivo`() = runTest {
        val vm = modelo()
        val historico = abono("p-historico", 40_000).copy(method = "CREDIT_CARD", tipAmount = 100.00)
        val detalleConAbono = cuenta(
            total = 110_000, pagado = 50_000, falta = 60_000, propina = 10_000, pagos = listOf(historico),
        )
        val final = detalleConAbono.copy(
            orderNumber = "M-42",
            subtotal = 950.00, discountAmount = 30.00, addedTaxAmount = 30.00, serviceChargeAmount = 50.00,
            paymentStatus = "PAID",
            preBillBalance = PreBillBalance(110_000, 110_000, 0, 10_000),
            payments = listOf(historico, abono("p-efectivo", 60_000)),
        )
        abrir(vm, semilla = 60_000, detalle = detalleConAbono)
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(final)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-efectivo", null, recordedAmountCents = 60_000))
        }
        val recibido = slot<ReceiptData>()
        coEvery { impresora.autoPrintReceipt(capture(recibido)) } returns Unit

        vm.confirmCashPreset(100_000)
        vm.finalizarUltimoPago(requireNotNull(vm.ultimoPagoDeMesa))
        runCurrent()

        assertEquals(true, vm.consumeCompletion()?.saldoConfirmado)
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
        val ticket = recibido.captured
        assertEquals("El total sale del GET final", 110_000, ticket.total)
        assertEquals(95_000, ticket.subtotal)
        assertEquals(3_000, ticket.discountAmount)
        assertEquals(3_000, ticket.taxAmount)
        assertEquals(5_000, ticket.serviceChargeAmount)
        assertEquals(10_000, ticket.tipAmount)
        assertEquals("M-42", ticket.orderNumber)
        assertNull(ticket.cashTendered)
        assertNull(ticket.changeAmount)
    }

    // MARK: - hz:14c40593:D4 (A10): el importe y la versión, de la misma lectura; y el dinero que entró a otra cuenta

    /** La mesa se abrió con $247.50 (versión 3); «Cobrar» la vuelve a leer y otra tablet ya había separado algo: $118.80 (versión 5). */
    @Test fun `el efectivo sin respuesta se guarda con el saldo y la version de la lectura del cobro`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, semilla = 24_750, detalle = cuenta(total = 11_880, falta = 11_880).copy(version = 5), versionVista = 3, prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(11_880, FormaPreparadaDeMesa.Efectivo(null))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } returns
            Result.failure(IOException("sin respuesta"))
        // Como el DAO de verdad: al pasar a la cola, la fila conserva la captura con que se apartó.
        coEvery { dao.insert(any(), any()) } coAnswers {
            secondArg<(() -> Unit)?>()?.invoke()
            val fila = firstArg<PendingPaymentEntity>()
            reservas[fila.id] = com.avoqado.pos.core.data.local.database.filaAlReemplazar(reservas[fila.id], fila, false)
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        val cuerpo = kotlinx.serialization.json.Json.parseToJsonElement(com.avoqado.pos.payment.data.PaymentSyncService.buildReplayBody(
            reservas.values.single(), "venue-1", esCobroDeOrden = true)) as kotlinx.serialization.json.JsonObject
        assertEquals(listOf("11880", "11880", "5"), listOf("amount", "expectedBalanceBeforeCents", "versionVista").map { cuerpo[it].toString() })
    }

    @Test fun `la transferencia que entro a otra cuenta lo dice, aqui y en el plano, y no que la cuenta ya se junto`() = runTest {
        val texto = "El cobro quedó en la cuenta #1001. Ábrela desde el plano."
        every { mesas.avisarAlPlano(any()) } returns Unit
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, semilla = 11_880, detalle = cuenta(total = 11_880, falta = 11_880), prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(11_880, FormaPreparadaDeMesa.Otro(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER)))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            marcarConciliado(arg(5))
            coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 0, falta = 0)
                .copy(status = "CANCELLED", juntadaCon = com.avoqado.pos.tables.data.CuentaDeOrigen("orden-0", "1001")))
            Result.success(OrderRepository.CashPayResult("p-otra", null, recordedAmountCents = 11_880, enOtraCuenta = texto))
        }

        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()

        val lectura = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA to texto, lectura.paso to lectura.aviso)
        io.mockk.verify(exactly = 1) { mesas.avisarAlPlano(texto) }
    }

    // hz:14c40593:D4 (A12, H41, visto en la D3): cobró sin red y, mientras, otra tablet deshizo la separación. El pago guardado subió bien a
    // la cuenta con la que se juntó, pero la pantalla sólo decía «Esta cuenta ya se juntó con otra…»: nada de que el cobro quedó.
    @Test fun `el efectivo guardado que sube a la cuenta con la que se junto dice donde quedo el cobro`() = runTest {
        simularDiscoDePreparacion()
        val estadoCola = MutableStateFlow<String?>("PENDING")
        every { dao.observarEstado(any()) } returns estadoCola
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            servidor.value = false
            Result.failure(IOException("sin conexión"))
        }
        val vm = modelo()
        abrir(vm, semilla = 12_870, detalle = cuenta(total = 12_870, falta = 12_870), prepararMedios = true)
        runCurrent()
        vm.prepararPagoDeMesa(12_870, FormaPreparadaDeMesa.Efectivo(12_870))
        vm.registrarPreparadosDeMesa(vm.preparacionDeMesa.value)
        runCurrent()
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)

        val fila = reservas.values.single()
        reservas[fila.id] = fila.copy(syncStatus = "SYNCED", q15ResultJson = """{"paymentId":"p-cola","orderId":"orden-1","amountCents":12870}""")
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(total = 0, falta = 0)
            .copy(status = "CANCELLED", juntadaCon = com.avoqado.pos.tables.data.CuentaDeOrigen("orden-0", "1001")))
        servidor.value = true
        estadoCola.value = "SYNCED"
        runCurrent()

        val lectura = vm.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA to "El cobro quedó en la cuenta #1001. Ábrela desde el plano.",
            lectura.paso to lectura.aviso)
    }

    @Test fun `sin ningun cobro registrado, la cuenta juntada dice que ya se junto`() = runTest {
        simularDiscoDePreparacion()
        val vm = modelo()
        abrir(vm, semilla = 12_870, detalle = cuenta(total = 0, falta = 0)
            .copy(status = "CANCELLED", juntadaCon = com.avoqado.pos.tables.data.CuentaDeOrigen("orden-0", "1001")), prepararMedios = true)
        runCurrent()
        val dice = vm.state.value.let { (it as? PaymentFlowState.LeyendoLaCuenta)?.aviso ?: (it as? PaymentFlowState.Error)?.message }
        assertEquals(com.avoqado.pos.payment.domain.CancelacionDeCobro.CUENTA_JUNTADA, dice)
    }
}
