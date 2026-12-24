package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.EfectivoDelPedido
import com.avoqado.pos.tables.data.*
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * D25 (Flautas, 20-nov): la hoja de una mesa con un abono de $10 decía «Cobrar cuenta • $60.00» y la cuenta «Por pagar $50.00».
 * La hoja dice lo mismo que la cuenta: con su saldo al día, lo que FALTA (o el total sin abonos); sin él (sin red, leyendo, sin
 * confirmar), la cuenta dice «Saldo por confirmar» y el botón va sin importe (QA en la SAMSUNG, 21-nov).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HojaDeLaMesaConAbonosTest {
    @get:Rule val main = MainDispatcherRule()
    private val venue = "v-hoja"
    private val cuenta = OpenCheckSummary("o1", "ORD-1", total = 60.0)
    private val mesa = DiningTable("t1", "4", openOrders = listOf(cuenta))
    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val cola = mockk<CashPaymentRepository>()
    private val drafts = TableRoundDraftStore(Files.createTempDirectory("hoja-mesa").toFile())
    private val session = TableSession()

    private fun detalle(pagado: Int, falta: Int) = OrderDetail(id = "o1", orderNumber = "ORD-1", total = 60.0,
        preBillBalance = PreBillBalance(orderTotalCents = 6000, totalPaidCents = pagado, remainingBalanceCents = falta))

    private fun vm(mesa: DiningTable = this.mesa): TablesViewModel {
        every { repository.tables } returns MutableStateFlow(listOf(mesa))
        every { repository.isLoading } returns MutableStateFlow(false)
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        coEvery { cola.efectivoDelPedido(any()) } returns EfectivoDelPedido.NINGUNO
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns venue
        return TablesViewModel(repository, mockk(relaxed = true), session, mockk(relaxed = true), storage, outbox,
            mockk(relaxed = true), FloorPlanRepository(mockk(relaxed = true), mockk(relaxed = true)), mockk(relaxed = true),
            mockk<ApiFuenteDeVersiones>(relaxed = true), mockk(relaxed = true), efectivoEnColaDeCobros = cola, draftStore = drafts)
            .also { it.discoParaFusionar = kotlin.coroutines.EmptyCoroutineContext }
    }

    private fun TestScope.textoDeLaHoja(subject: TablesViewModel, check: OpenCheckSummary = cuenta): String {
        subject.leerSaldoDeLaHoja(mesa.copy(openOrders = listOf(check))); advanceUntilIdle()
        return textoCobrarCuenta(check, subject.saldoDeLaHoja.value)
    }

    @Test fun `D25 con red y un abono el boton dice lo que falta, no el total`() = runTest {
        coEvery { repository.getOrderDetail(venue, "o1") } returns Result.success(detalle(pagado = 1000, falta = 5000))
        val subject = vm()
        try { assertEquals("Cobrar lo que falta • $50.00", textoDeLaHoja(subject)) } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D25 con red y sin abonos el boton no cambia`() = runTest {
        coEvery { repository.getOrderDetail(venue, "o1") } returns Result.success(detalle(pagado = 0, falta = 6000))
        val subject = vm()
        try { assertEquals("Cobrar cuenta • $60.00", textoDeLaHoja(subject)) } finally { subject.viewModelScope.cancel() }
    }

    // QA SAMSUNG 21-nov (M4): la cuenta ya abierta con red, guardada en el aparato; sin red la cuenta dice «Saldo por confirmar».
    @Test fun `D25 sin red la hoja no promete el importe guardado que la cuenta no confirma`() = runTest {
        drafts.save(venue, "o1", emptyList(), emptyMap(), cachedCheck = detalle(pagado = 1000, falta = 5000))
        coEvery { repository.getOrderDetail(venue, "o1") } returns Result.failure(IOException("sin red"))
        val subject = vm()
        try { assertEquals("Cobrar cuenta", textoDeLaHoja(subject)) } finally { subject.viewModelScope.cancel() }
    }

    // Mesa que este aparato nunca abrió: sin red decía «Cobrar cuenta • $25.00» (el total del plano) y la cuenta «Saldo por confirmar».
    @Test fun `D25 sin red y sin nada guardado tampoco dice el total del plano`() = runTest {
        coEvery { repository.getOrderDetail(venue, "o1") } returns Result.failure(IOException("sin red"))
        val subject = vm()
        try { assertEquals("Cobrar cuenta", textoDeLaHoja(subject)) } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D25 mientras se lee la cuenta no hay importe, y al llegar si`() = runTest {
        val respuesta = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repository.getOrderDetail(venue, "o1") } coAnswers { respuesta.await() }
        val subject = vm()
        try {
            assertEquals("Cobrar cuenta", textoDeLaHoja(subject))
            respuesta.complete(Result.success(detalle(pagado = 1000, falta = 5000))); advanceUntilIdle()
            assertEquals("Cobrar lo que falta • $50.00", textoCobrarCuenta(cuenta, subject.saldoDeLaHoja.value))
        } finally { subject.viewModelScope.cancel() }
    }

    // Servidor viejo sin `preBillBalance` y con un pago: la cuenta dice «Saldo por confirmar» (la suma a mano se equivoca).
    @Test fun `D25 con un saldo sin confirmar la hoja tampoco da importe`() = runTest {
        coEvery { repository.getOrderDetail(venue, "o1") } returns Result.success(OrderDetail(id = "o1", total = 60.0,
            payments = listOf(OrderDetailPayment(id = "p1", amount = 10.0, status = "COMPLETED"))))
        val subject = vm()
        try { assertEquals("Cobrar cuenta", textoDeLaHoja(subject)) } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D25 el saldo de otra cuenta o de un total que ya cambio no se usa`() {
        val saldo = SaldoDeLaHoja("o1", totalDelPlanoCents = 6000, pagadoCents = 1000, porPagarCents = 5000)
        assertEquals("Cobrar lo que falta • $50.00", textoCobrarCuenta(cuenta, saldo))
        // Otra caja agregó una ronda: el plano ya dice $80 y lo leído ($50) quedó viejo hasta releer.
        assertEquals("Cobrar cuenta", textoCobrarCuenta(cuenta.copy(total = 80.0), saldo))
        assertEquals("Cobrar cuenta", textoCobrarCuenta(cuenta.copy(id = "o2"), saldo))
        assertEquals("Cobrar cuenta • Por sincronizar", textoCobrarCuenta(cuenta.copy(isProvisional = true), null))
    }

    @Test fun `D25 la hoja y la cuenta sacan el saldo de la misma funcion`() {
        fun fuente(nombre: String): String {
            val path = "src/main/java/com/avoqado/pos/tables/presentation/$nombre"
            return listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        }
        assertTrue(fuente("TableOrderViewModel.kt").contains("?.let(::saldoDelCheque) ?: SaldoDeMesa.soloSaldo(0)"))
        assertTrue(fuente("TablesViewModel.kt").contains("?.let(::saldoDelCheque)"))
    }

    @Test fun `D25 el boton abre la cuenta (su Pagar cobra lo que falta), nunca un cobro por el total`() = runTest {
        val subject = vm()
        try {
            var abrio = 0
            subject.startOrdering(mesa) { abrio++ }
            assertEquals(1, abrio)
            assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)
        } finally { subject.viewModelScope.cancel() }
        val path = "src/main/java/com/avoqado/pos/tables/presentation/TablesScreen.kt"
        val source = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        val boton = source.substringAfter("text = textoCobrarCuenta(").substringBefore("fullWidth")
        assertTrue(boton.contains("viewModel.startOrdering(table, onReady = onOpenTableOrder)"))
        assertFalse(source.contains("startCobrar("))
    }

    /** «Cancelar cuenta» de la hoja de [cual], confirmada por el SERVIDOR; contesta lo que leyó el MESERO en el plano (H65: la hoja se cierra). */
    private fun TestScope.cancelar(cuentas: List<OpenCheckSummary>, cual: OpenCheckSummary): String? {
        coEvery { repository.cancelOrder(any(), any(), any(), any()) } returns Result.success(Aplicado.AHORA)
        val subject = vm(mesa.copy(openOrders = cuentas))
        try {
            subject.anularCuenta(mesa.copy(openOrders = listOf(cual)), "Error"); advanceUntilIdle()
            assertEquals(TableActionState.Idle, subject.actionState.value)
            assertFalse("salió bien: ni fallo ni «sin conexión»", subject.actionIsError.value || subject.actionEsAviso.value)
            return subject.actionMessage.value
        } finally { subject.viewModelScope.cancel() }
    }

    // hz:14c40593:D4 (H58)
    @Test fun `desde el plano, cancelar una de las dos cuentas no anuncia la mesa liberada`() = runTest {
        val segunda = OpenCheckSummary("o2", "ORD-2", total = 40.0)
        assertEquals("Cuenta cancelada — Mesa 4 - 2", cancelar(listOf(cuenta, segunda), segunda))
        assertEquals("Cuenta cancelada — Mesa 4 liberada", cancelar(listOf(cuenta), cuenta))
    }

    // H64: la hoja y las acciones del plano usan una sola cuenta; el número es el lugar que lleva en «Cuentas de la mesa».
    private val dos = mesa.copy(openOrders = listOf(cuenta, OpenCheckSummary("o2", "ORD-2", total = 40.0)))

    @Test fun `con varias cuentas dice cual se usa, con el lugar que lleva en «Cuentas de la mesa»`() {
        assertEquals("cuenta 1 de 2", cuentaQueSeUsa(dos))
        assertEquals("la mesa apunta a la segunda", "cuenta 2 de 2", cuentaQueSeUsa(dos.copy(currentOrder = TableOrder("o2", "ORD-2"))))
        assertEquals("apunta a una que ya se cobró", "cuenta 1 de 2", cuentaQueSeUsa(dos.copy(currentOrder = TableOrder("o9", "ORD-9"))))
        assertNull("una sola", cuentaQueSeUsa(mesa))
        assertNull("libre", cuentaQueSeUsa(DiningTable("t2", "5")))
    }

    @Test fun `el aviso nombra la mesa solo si hay varias elegidas, y se salta las de una cuenta`() {
        assertEquals(listOf("Sólo se cancela la cuenta 1 de 2 (\$60.00). Las demás siguen abiertas."), avisosDeUnaSolaCuenta(listOf(dos), "se cancela"))
        val otra = dos.copy(id = "t3", number = "7", currentOrder = TableOrder("o2", "ORD-2"))
        assertEquals(listOf("Mesa 4: sólo se cancela la cuenta 1 de 2 (\$60.00). Las demás siguen abiertas.",
            "Mesa 7: sólo se cancela la cuenta 2 de 2 (\$40.00). Las demás siguen abiertas."),
            avisosDeUnaSolaCuenta(listOf(dos, mesa.copy(id = "t2", number = "5"), otra), "se cancela"))
        assertEquals(emptyList<String>(), avisosDeUnaSolaCuenta(listOf(mesa), "se cancela"))
    }

    @Test fun `al asignar, el resultado dice que cuenta se asigno, y con una cuenta por mesa no cambia`() {
        fun texto(ok: Int, enCola: Int, fail: Int, vararg mesas: DiningTable) = textoDeAsignarLote("Ana", ok, enCola, fail, mesas.toList())
        assertEquals("1 cuenta asignada a Ana", texto(1, 0, 0, mesa))
        assertEquals("1 cuenta asignada a Ana. Sólo se asignó la cuenta 1 de 2 (\$60.00). Las demás siguen abiertas.", texto(1, 0, 0, dos))
        assertEquals("2 cuentas asignadas a Ana. Mesa 4: sólo se asignó la cuenta 1 de 2 (\$60.00). Las demás siguen abiertas.",
            texto(2, 0, 0, dos, mesa.copy(id = "t2", number = "5")))
        assertEquals("sin internet todavía no se asignó", "1 se aplicará al sincronizar. Sólo se asigna la cuenta 1 de 2 (\$60.00). Las demás siguen abiertas.",
            texto(0, 1, 0, dos))
        assertEquals("no se sabe cuál falló", "1 cuenta asignada a Ana, 1 falló", texto(1, 0, 1, dos, mesa.copy(id = "t2", number = "5")))
        assertEquals("sin confirmar", "0 cuentas asignadas a Ana", texto(0, 0, 0, dos))
    }

    @Test fun `la hoja, Cancelar, Cortesia, Mover y Asignar lo dicen`() {
        val path = "src/main/java/com/avoqado/pos/tables/presentation/TablesScreen.kt"
        val source = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        listOf("cuentaQueSeUsa(table)?.let", "avisos = avisosDeUnaSolaCuenta(listOf(foto), \"se cancela\")",
            "avisos = avisosDeUnaSolaCuenta(seleccionDelDialogo, \"se cancela\")", "avisos = avisosDeUnaSolaCuenta(selectedOccupied, \"se da de cortesía\")",
            "description = avisosDeUnaSolaCuenta(listOf(source), \"se mueve\")", "textoDeAsignarLote(staff.fullName, ok, enCola, fail, mesas)",
            "durationMs = if (mensaje.length > 60) 6000L else 1600L").forEach { assertTrue(it, source.contains(it)) }
    }

    // H59: con la respuesta del pago perdida, el efectivo espera en la cola de cobros y con red la cancelación saldría antes que él.
    @Test fun `desde el plano, con efectivo en la cola de cobros la cuenta no se cancela y se dice por que`() = runTest {
        coEvery { repository.cancelOrder(any(), any(), any(), any()) } returns Result.success(Aplicado.AHORA)
        val subject = vm()
        coEvery { cola.efectivoDelPedido("o1") } returns EfectivoDelPedido.EN_COLA
        var lote: Triple<Int, Int, String?>? = null
        try {
            subject.anularCuenta(mesa, "Error"); advanceUntilIdle()
            assertEquals(TableActionState.Error(CUENTA_CON_PAGOS_SIN_CANCELAR), subject.actionState.value)
            subject.bulkAnular(listOf(mesa), "Error") { ok, fail, motivo -> lote = Triple(ok, fail, motivo) }; advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        assertEquals(Triple(0, 1, "Mesa 4: $CUENTA_CON_PAGOS_SIN_CANCELAR"), lote)
        coVerify(exactly = 0) { repository.cancelOrder(any(), any(), any(), any()) }
    }
}
