package com.avoqado.pos.orders.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderPaymentInfo
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.transactions.data.LecturaDeDetalle
import com.avoqado.pos.transactions.data.TransactionRepository
import com.avoqado.pos.transactions.data.model.ResultadoLigaRecibo
import com.avoqado.pos.transactions.data.model.TonoDelAviso
import com.avoqado.pos.transactions.data.model.Transaction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:06263b22:D1 (founder, 3-dic): en un negocio sin cocina el detalle de Más › Pedidos sólo ofrecía «Reimprimir comanda»
 * (que dice en rojo «No salió la comanda de: SIN ESTACIÓN») y el ticket sólo se reimprimía en Ventas. «Imprimir ticket»
 * reutiliza la MISMA reimpresión de Ventas, un ticket por cobro; «Reimprimir comanda» sólo se ofrece si hay cocina.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OrdersImprimirTicketTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repository = mockk<OrdersRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val transactions = mockk<TransactionRepository>()
    private val printer = mockk<PrinterService>()
    private val printConfigRepository = mockk<PrintConfigRepository>()
    private val roleManager = mockk<RoleManager>()

    private val guardadas = MutableStateFlow<List<SavedPrinter>>(emptyList())
    private val config = MutableStateFlow(PrintConfig())
    private val descargada = MutableStateFlow<String?>("venue-1")
    private val pedido = MutableStateFlow<OrderDetail?>(null)

    private val recibos = SavedPrinter(id = "r", name = "BIXOLON", connectionType = "usb", address = "usb:cola:BIXOLON", roles = listOf("receipt"))
    private val cocina = SavedPrinter(id = "c", name = "Cocina", connectionType = "usb", address = "usb:cola:Cocina", roles = listOf("kitchen"))

    private fun cobro(id: String, monto: Double, status: String = "COMPLETED", propina: Double = 0.0) =
        OrderPaymentInfo(id = id, amount = monto, tipAmount = propina, method = "CASH", status = status)

    private fun pedidoCon(vararg pagos: OrderPaymentInfo) = OrderDetail(id = "orden-1", orderNumber = "ORD-1", payments = pagos.toList())

    @Before
    fun setup() {
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.userId } returns "staff-1"
        every { secureStorage.venueName } returns "World Tea"
        every { repository.selectedOrder } returns pedido
        every { repository.orders } returns MutableStateFlow(emptyList())
        every { repository.avisoDeLaLista } returns MutableStateFlow<String?>(null)
        every { repository.copiaVistaA } returns MutableStateFlow<Long?>(null)
        every { repository.lecturaDelServidorEn } returns MutableStateFlow<Long?>(null)
        every { repository.listaSinRed } returns MutableStateFlow(false)
        every { printer.savedPrinters } returns guardadas
        every { printConfigRepository.config } returns config
        every { printConfigRepository.descargada } returns descargada
        coEvery { printConfigRepository.refresh(any()) } returns Unit
        every { roleManager.hasVenuePermission("payments:read", any()) } returns true
        coEvery { transactions.fetchReceiptLink(any()) } returns ResultadoLigaRecibo.SinRed
        coEvery { transactions.leerDetalle(any(), any(), any()) } answers {
            LecturaDeDetalle(Transaction(id = firstArg(), orderNumber = "ORD-1", method = "CASH", amount = 100.0))
        }
        coEvery { printer.manualPrintReceipt(any()) } returns PrinterService.PrintOutcome.Printed(1)
    }

    private fun vm(conDependencias: Boolean = true): OrdersViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO })
        return if (conDependencias) {
            OrdersViewModel(
                repository, factory, mockk(relaxed = true), secureStorage, mockk(relaxed = true), null,
                transactions, printer, printConfigRepository, roleManager,
            )
        } else {
            OrdersViewModel(repository, factory, mockk(relaxed = true), secureStorage, mockk(relaxed = true))
        }
    }

    private fun OrdersViewModel.elegir(order: OrderDetail) {
        pedido.value = order
        selectOrder(order.id)
    }

    @Test
    fun `un cobro imprime un ticket con la reimpresion de Ventas`() = runTest {
        val vm = vm()
        vm.elegir(pedidoCon(cobro("pago-1", 135.0)))

        vm.imprimirTicket("orden-1", "pago-1")
        advanceUntilIdle()

        coVerify(exactly = 1) { printer.manualPrintReceipt(any()) }
        coVerify(exactly = 1) { transactions.leerDetalle("pago-1", "staff-1", "venue-1") }
        // Sin liga (SinRed) el papel sale igual y lo dice en ámbar, como en Ventas.
        assertEquals(TonoDelAviso.AVISO, vm.avisoDelTicket.value?.tono)
        assertTrue(vm.avisoDelTicket.value!!.mensaje.startsWith("Recibo impreso"))
    }

    @Test
    fun `un boton por cobro con los mismos cobros que Ventas`() {
        val vm = vm()
        val pedido = pedidoCon(
            cobro("pago-1", 60.0), cobro("pago-2", 75.0), cobro("devolucion", -60.0), cobro("fallido", 10.0, "FAILED"),
            cobro("en-vuelo", 20.0, "PROCESSING"), cobro("cortesia", 0.0), cobro("propina", 0.0, propina = 50.0),
            cobro("viejo", 80.0, "REFUNDED"), cobro("devolucion-propina", 0.0, propina = -10.0),
        )
        assertEquals(listOf("pago-1", "pago-2", "cortesia", "propina", "viejo"), vm.cobrosConTicket(pedido).map { it.id })
    }

    @Test
    fun `en una venta pagada en partes cada boton imprime solo su cobro`() = runTest {
        val vm = vm()
        vm.elegir(pedidoCon(cobro("pago-1", 60.0), cobro("pago-2", 75.0)))

        vm.imprimirTicket("orden-1", "pago-2")
        advanceUntilIdle()

        coVerify(exactly = 1) { printer.manualPrintReceipt(any()) }
        coVerify(exactly = 0) { transactions.leerDetalle("pago-1", any(), any()) }
        coVerify(exactly = 1) { transactions.leerDetalle("pago-2", any(), any()) }
    }

    @Test
    fun `una devolucion no se imprime aunque se pida`() = runTest {
        val vm = vm()
        vm.elegir(pedidoCon(cobro("pago-1", 60.0), cobro("devolucion", -60.0)))

        vm.imprimirTicket("orden-1", "devolucion")
        advanceUntilIdle()

        coVerify(exactly = 0) { transactions.leerDetalle(any(), any(), any()) }
        coVerify(exactly = 0) { printer.manualPrintReceipt(any()) }
    }

    @Test
    fun `sin red no imprime nada y lo dice sin rojo`() = runTest {
        coEvery { transactions.leerDetalle(any(), any(), any()) } returns LecturaDeDetalle(null, sinRespuesta = true)
        val vm = vm()
        vm.elegir(pedidoCon(cobro("pago-1", 135.0)))

        vm.imprimirTicket("orden-1", "pago-1")
        advanceUntilIdle()

        coVerify(exactly = 0) { printer.manualPrintReceipt(any()) }
        assertEquals(TonoDelAviso.AVISO, vm.avisoDelTicket.value?.tono)
        assertTrue(vm.avisoDelTicket.value!!.mensaje.startsWith("Sin conexión"))
    }

    @Test
    fun `si el servidor no lo da es error y no imprime`() = runTest {
        coEvery { transactions.leerDetalle(any(), any(), any()) } returns LecturaDeDetalle(null)
        val vm = vm()
        vm.elegir(pedidoCon(cobro("pago-1", 135.0)))

        vm.imprimirTicket("orden-1", "pago-1")
        advanceUntilIdle()

        coVerify(exactly = 0) { printer.manualPrintReceipt(any()) }
        assertEquals(TonoDelAviso.ERROR, vm.avisoDelTicket.value?.tono)
    }

    @Test
    fun `sin papel lo dice en rojo`() = runTest {
        coEvery { printer.manualPrintReceipt(any()) } returns PrinterService.PrintOutcome.OutOfPaper
        val vm = vm()
        vm.elegir(pedidoCon(cobro("pago-1", 135.0)))

        vm.imprimirTicket("orden-1", "pago-1")
        advanceUntilIdle()

        assertEquals(TonoDelAviso.ERROR, vm.avisoDelTicket.value?.tono)
        assertEquals("La impresora no tiene papel", vm.avisoDelTicket.value?.mensaje)
    }

    @Test
    fun `un doble toque imprime una sola vez`() = runTest {
        val suelta = CompletableDeferred<Unit>()
        coEvery { printer.manualPrintReceipt(any()) } coAnswers { suelta.await(); PrinterService.PrintOutcome.Printed(1) }
        val vm = vm()
        vm.elegir(pedidoCon(cobro("pago-1", 135.0), cobro("pago-2", 20.0)))

        vm.imprimirTicket("orden-1", "pago-1")
        advanceUntilIdle()
        assertTrue(vm.imprimiendoTicket.value)
        vm.imprimirTicket("orden-1", "pago-1")
        vm.imprimirTicket("orden-1", "pago-2")
        suelta.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { printer.manualPrintReceipt(any()) }
        assertFalse(vm.imprimiendoTicket.value)
    }

    @Test
    fun `el aviso es del pedido que lo pidio`() = runTest {
        val vm = vm()
        vm.elegir(pedidoCon(cobro("pago-1", 135.0)))
        vm.imprimirTicket("orden-1", "pago-1")
        advanceUntilIdle()

        vm.elegir(OrderDetail(id = "orden-2", payments = listOf(cobro("pago-9", 20.0))))
        assertNull(vm.avisoDelTicket.value)
    }

    @Test
    fun `una cuenta que todavia debe no ofrece ticket`() {
        val vm = vm()
        assertTrue(vm.cobrosConTicket(pedidoCon(cobro("abono", 100.0)).copy(paymentStatus = "PARTIAL")).isEmpty())
        assertTrue(vm.cobrosConTicket(pedidoCon(cobro("abono", 100.0)).copy(paymentStatus = "PENDING")).isEmpty())
        assertEquals(1, vm.cobrosConTicket(pedidoCon(cobro("pago", 100.0)).copy(paymentStatus = "PAID")).size)
    }

    @Test
    fun `sin permiso de ver los cobros no se ofrece`() {
        every { roleManager.hasVenuePermission("payments:read", any()) } returns false
        assertTrue(vm().cobrosConTicket(pedidoCon(cobro("pago-1", 135.0))).isEmpty())
    }

    @Test
    fun `la comanda solo se ofrece si el negocio tiene cocina`() = runTest {
        val vm = vm()
        backgroundScope.launch { vm.ofreceComanda.collect {} }
        // Sólo «Sin comanda» y la de recibos: negocio sin cocina (la regla con la que el cobro ya no avisa).
        guardadas.value = listOf(recibos)
        config.value = PrintConfig(stations = listOf(StationInfo(id = "s", name = "Sin comanda", sendsComanda = false)))
        advanceUntilIdle()
        assertFalse(vm.ofreceComanda.value)
        // Sin estaciones y sin impresora de cocina (los negocios que nunca configuraron estaciones): tampoco.
        config.value = PrintConfig()
        advanceUntilIdle()
        assertFalse(vm.ofreceComanda.value)

        config.value = PrintConfig(stations = listOf(StationInfo(id = "k", name = "Cocina")))
        advanceUntilIdle()
        assertTrue(vm.ofreceComanda.value)

        config.value = PrintConfig()
        guardadas.value = listOf(recibos, cocina)
        advanceUntilIdle()
        assertTrue(vm.ofreceComanda.value)
    }

    @Test
    fun `sin la config descargada la comanda se sigue ofreciendo y cambia en cuanto llega`() = runTest {
        // Codex código r1 #1 y #2: caja recién instalada, arranque sin red o copia vieja del aparato: un «no hay cocina» sólo se
        // le cree a la config descargada. Y el detalle abierto cambia solo cuando llega, aunque el contenido sea el mismo.
        descargada.value = null
        guardadas.value = listOf(recibos)
        config.value = PrintConfig()
        val vm = vm()
        backgroundScope.launch { vm.ofreceComanda.collect {} }
        advanceUntilIdle()
        assertTrue(vm.ofreceComanda.value)

        descargada.value = "venue-1"
        advanceUntilIdle()
        assertFalse(vm.ofreceComanda.value)

        // La config descargada es de otra sucursal: tampoco se le cree.
        descargada.value = "otra"
        advanceUntilIdle()
        assertTrue(vm.ofreceComanda.value)
    }

    @Test
    fun `abrir un pedido no vuelve a pedir la config de impresion`() = runTest {
        // Codex código r3 #1: dos respuestas de la misma sucursal en vuelo podían dejar en disco la vieja.
        val vm = vm()
        vm.elegir(pedidoCon(cobro("pago-1", 135.0)))
        advanceUntilIdle()
        coVerify(exactly = 0) { printConfigRepository.refresh(any()) }
    }

    @Test
    fun `un cobro que ya es de otra venta no se imprime`() = runTest {
        // Codex código r3 #4: soporte movió el cobro a otra cuenta mientras este pedido seguía en pantalla.
        coEvery { transactions.leerDetalle(any(), any(), any()) } answers {
            LecturaDeDetalle(Transaction(id = firstArg(), orderNumber = "ORD-2", method = "CASH", amount = 100.0))
        }
        val vm = vm()
        vm.elegir(pedidoCon(cobro("pago-1", 135.0)))

        vm.imprimirTicket("orden-1", "pago-1")
        advanceUntilIdle()

        coVerify(exactly = 0) { printer.manualPrintReceipt(any()) }
        assertEquals(TonoDelAviso.ERROR, vm.avisoDelTicket.value?.tono)
    }

    @Test
    fun `sin las dependencias nuevas se queda como hoy`() {
        val vm = vm(conDependencias = false)
        assertTrue(vm.ofreceComanda.value)
        assertTrue(vm.cobrosConTicket(pedidoCon(cobro("pago-1", 135.0))).isEmpty())
    }
}
