package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import androidx.room.InvalidationTracker
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.PaymentSyncStatus
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.model.ColaDelCobro
import com.avoqado.pos.payment.presentation.PaymentCompletion
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailPayment
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class TableSiguienteParteTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val temporal = TemporaryFolder()

    private val venue = "sucursal"
    private val idCuenta = "cuenta"
    private val conectada = MutableStateFlow(true)
    private val servidorMudo = MutableStateFlow(false)
    private val session = TableSession()
    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns venue }
    private val pagosLocales = mockk<PendingPaymentDao>()
    private val sincronizador = mockk<PaymentSyncService>(relaxed = true)
    private val cambiosEnCola = MutableSharedFlow<Set<String>>(replay = 1)
    private val database = mockk<AvoqadoDatabase>().also { db ->
        val invalidaciones = mockk<InvalidationTracker>()
        every { invalidaciones.createFlow("pending_payments", "pos_sync_intents", emitInitialState = true) } returns cambiosEnCola
        every { db.invalidationTracker } returns invalidaciones
    }

    private fun pagoLocal(estado: PaymentSyncStatus, motivo: String? = null) = PendingPaymentEntity(
        id = "abono", venueId = venue, orderId = idCuenta, amountCents = 40_000, tipCents = 0,
        paymentType = "ORDER", method = "CASH", staffId = "cajera", syncStatus = estado.name, q15Reason = motivo,
    )

    private fun cuenta(totalCents: Int = 100_000, pagadoCents: Int = 0) = OrderDetail(
        id = idCuenta,
        total = totalCents / 100.0,
        preBillBalance = PreBillBalance(totalCents, pagadoCents, totalCents - pagadoCents),
        payments = if (pagadoCents == 0) emptyList() else
            listOf(OrderDetailPayment("abono", pagadoCents / 100.0, 0.0, "COMPLETED")),
    )

    private fun mesa(provisional: Boolean = false, localOrderId: String? = null, borradores: TableRoundDraftStore? = null): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        coEvery { repository.getOrderDetail(venue, idCuenta) } returns Result.success(cuenta())
        every { outbox.acks } returns MutableSharedFlow()
        every { outbox.pendingCount } returns MutableStateFlow(0)
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        coEvery { pagosLocales.forVenue(venue) } returns emptyList()
        val drafts = if (provisional) TableRoundDraftStore(temporal.newFolder()).also(::guardarRondaYAbono) else borradores
        session.start(TableSession.Active(
            tableId = "mesa", tableNumber = "5", areaName = null, orderId = idCuenta, orderNumber = "1",
            version = 1, totalCents = 100_000, mode = TableSession.Mode.ORDERING,
            isProvisional = provisional, localOrderId = localOrderId,
        ), venue)
        return TableOrderViewModel(
            repository = repository,
            tableSession = session,
            printConfigRepository = mockk<PrintConfigRepository>(relaxed = true).also {
                every { it.getCurrentConfig() } returns PrintConfig()
            },
            comandaPrinter = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            secureStorage = storage,
            syncOutbox = outbox,
            productsRepository = mockk(relaxed = true),
            connectivityMonitor = mockk<ConnectivityMonitor>(relaxed = true).also {
                every { it.isConnected } returns conectada
                every { it.sinRespuesta } returns servidorMudo
            },
            timeEntryRepository = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true),
            comandasPendientesStore = mockk(relaxed = true),
            draftStore = drafts,
            efectivoEnColaDeCobros = CashPaymentRepository(storage, pagosLocales),
            paymentSyncService = sincronizador,
            database = database,
        ).also { it.discoParaFusionar = kotlin.coroutines.EmptyCoroutineContext }
    }

    private fun guardarRondaYAbono(drafts: TableRoundDraftStore) {
        val ronda = TableOrderViewModel.PendingLine(
            CartItem(type = CartItemType.CustomAmount, name = "Ronda", unitPrice = 100_000), null,
        )
        drafts.save(venue, idCuenta, emptyList(), mapOf("ronda" to listOf(ronda)))
        val tipos = setOf(SyncIntentTypes.OPEN_TABLE, SyncIntentTypes.ADD_ITEMS, SyncIntentTypes.PAY_CASH)
        coEvery { outbox.trabajoSinResolverDeLaOrden(venue, setOf(idCuenta)) } returns TrabajoSinResolver(3, 0, tipos, 40_000)
        coEvery { outbox.filasSinResolverDeLaOrden(venue, setOf(idCuenta)) } returns listOf(
            FilaDeLaOrden("apertura", SyncIntentTypes.OPEN_TABLE, SyncIntentEntity.STATUS_PENDING, null),
            FilaDeLaOrden("ronda", SyncIntentTypes.ADD_ITEMS, SyncIntentEntity.STATUS_PENDING, null),
            FilaDeLaOrden("abono", SyncIntentTypes.PAY_CASH, SyncIntentEntity.STATUS_PENDING, 40_000),
        )
    }

    @Test fun `P1 con conexion un abono en la cola de pagos bloquea Pagar y pide esperar`() = runTest {
        val mesa = mesa()
        try {
            mesa.loadCheck()
            advanceUntilIdle()
            coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.PENDING))

            assertFalse(mesa.preparePagar())
            assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)
            assertEquals("Esperando que suba el pago anterior", mesa.blockedNotice.value)
            verify(exactly = 1) { sincronizador.syncNow() }
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 al volver la conexion un abono en el outbox frena incluso la mesa provisional`() = runTest {
        val mesa = mesa(provisional = true)
        try {
            assertFalse(mesa.preparePagar())
            assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)
            assertEquals("Esperando que suba el pago anterior", mesa.blockedNotice.value)
            verify(exactly = 1) { sincronizador.syncNow() }
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 el aviso de pending payments pasa a revision y desaparece al confirmar el pago`() = runTest {
        val mesa = mesa()
        try {
            coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.PENDING))
            assertFalse(mesa.preparePagar())
            assertEquals(MESA_COBRO_SIN_SINCRONIZAR, mesa.blockedNotice.value)

            coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.FAILED))
            cambiosEnCola.emit(setOf("pending_payments"))
            advanceUntilIdle()
            assertEquals("la cajera no volvió a tocar Pagar", MESA_COBRO_POR_REVISAR, mesa.blockedNotice.value)
            assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)

            coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.SYNCED))
            coEvery { repository.getOrderDetail(venue, idCuenta) } returns Result.success(cuenta(100_000, 40_000))
            cambiosEnCola.emit(setOf("pending_payments"))
            advanceUntilIdle()
            assertNull(mesa.blockedNotice.value)
            assertTrue(mesa.chequeAlDia.value)
            assertTrue(mesa.preparePagar())
            assertEquals(60_000, session.current()?.totalCents)
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 si el acuse llega antes de la notificacion no se puede cobrar con el saldo anterior`() = runTest {
        val mesa = mesa()
        try {
            coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.PENDING))
            assertFalse(mesa.preparePagar())
            coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.SYNCED))
            coEvery { repository.getOrderDetail(venue, idCuenta) } returns Result.success(cuenta(100_000, 40_000))

            assertFalse(mesa.preparePagar())
            assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)
            advanceUntilIdle()
            assertTrue(mesa.preparePagar())
            assertEquals(60_000, session.current()?.totalCents)
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 un outbox que se retiene sin cambiar de PENDING muestra revision y respeta avisos ajenos`() = runTest {
        val mesa = mesa()
        val ids = setOf(idCuenta)
        val trabajo = TrabajoSinResolver(1, 0, setOf(SyncIntentTypes.PAY_CASH), 40_000)
        val fila = FilaDeLaOrden("abono", SyncIntentTypes.PAY_CASH, SyncIntentEntity.STATUS_PENDING, 40_000)
        try {
            coEvery { outbox.trabajoSinResolverDeLaOrden(venue, ids) } returns trabajo
            coEvery { outbox.filasSinResolverDeLaOrden(venue, ids) } returns listOf(fila)
            assertFalse(mesa.preparePagar())
            assertEquals(MESA_COBRO_SIN_SINCRONIZAR, mesa.blockedNotice.value)

            coEvery { outbox.filasSinResolverDeLaOrden(venue, ids) } returns listOf(fila.copy(requiereRevision = true))
            cambiosEnCola.emit(setOf("pos_sync_intents"))
            advanceUntilIdle()
            assertEquals(MESA_COBRO_POR_REVISAR, mesa.blockedNotice.value)

            mesa.showBlockedReason("Otro aviso de la mesa")
            coEvery { outbox.trabajoSinResolverDeLaOrden(venue, ids) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
            cambiosEnCola.emit(setOf("pos_sync_intents"))
            advanceUntilIdle()
            assertEquals("Otro aviso de la mesa", mesa.blockedNotice.value)
        } finally { mesa.viewModelScope.cancel() }
    }

    // MARK: - hz:2218efb2:D3: el efectivo se guardó con el id con que esta tablet abrió la mesa sin internet

    /** La mesa ya subió: el acuse de su apertura quedó en disco y desde el plano se abre con su id del SERVIDOR. */
    private fun discoDeLaMesaQueYaSubio(): File =
        temporal.newFolder().also { TableRoundDraftStore(it).promote(venue, "apertura-local", idCuenta) }

    private suspend fun noSeVuelveACobrar(mesa: TableOrderViewModel) {
        for ((fila, aviso) in listOf(
            pagoLocal(PaymentSyncStatus.PENDING) to MESA_COBRO_SIN_SINCRONIZAR,
            pagoLocal(PaymentSyncStatus.PENDING, ConciliacionDelCobro.PRICE_PROOF_PENDING) to MESA_COBRO_POR_REVISAR,
            pagoLocal(PaymentSyncStatus.EN_VUELO) to MESA_COBRO_POR_REVISAR,
            pagoLocal(PaymentSyncStatus.FAILED) to MESA_COBRO_POR_REVISAR,
        )) {
            coEvery { pagosLocales.forVenue(venue) } returns listOf(fila.copy(orderId = "apertura-local"))
            assertFalse("${fila.syncStatus} ${fila.q15Reason}", mesa.preparePagar())
            assertEquals(aviso, mesa.blockedNotice.value)
            assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)
        }
    }

    @Test fun `P1 al reabrir la mesa desde el plano se encuentra el efectivo guardado con su id de aqui`() = runTest {
        val disco = TableRoundDraftStore(discoDeLaMesaQueYaSubio())
        // Se cobró con la cuenta recién subida y la tablet volvió al plano: la sesión ya no recuerda el id de aquí.
        session.start(TableSession.Active(tableId = "mesa", tableNumber = "5", areaName = null, orderId = idCuenta, orderNumber = "1", version = 1,
            totalCents = 100_000, mode = TableSession.Mode.PAYING, localOrderId = "apertura-local"), venue)
        session.finalizar(venue, setOf(idCuenta))
        val mesa = mesa(borradores = disco)
        try {
            mesa.loadCheck(); advanceUntilIdle()
            noSeVuelveACobrar(mesa)
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 con la app recien abierta se encuentra el efectivo guardado con su id de aqui`() = runTest {
        val mesa = mesa(borradores = TableRoundDraftStore(discoDeLaMesaQueYaSubio()))
        try {
            mesa.loadCheck(); advanceUntilIdle()
            noSeVuelveACobrar(mesa)
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `el efectivo de otra mesa abierta sin internet no detiene a esta`() = runTest {
        val mesa = mesa(borradores = TableRoundDraftStore(discoDeLaMesaQueYaSubio()))
        try {
            mesa.loadCheck(); advanceUntilIdle()
            coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.PENDING).copy(orderId = "otra-local"))
            assertTrue(mesa.preparePagar())
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 un efectivo rechazado del outbox ofrece la revision existente`() = runTest {
        val mesa = mesa(localOrderId = "apertura-local")
        val ids = setOf(idCuenta, "apertura-local")
        coEvery { outbox.trabajoSinResolverDeLaOrden(venue, ids) } returns
            TrabajoSinResolver(1, 1, setOf(SyncIntentTypes.PAY_CASH), 0)
        coEvery { outbox.filasSinResolverDeLaOrden(venue, ids) } returns listOf(
            FilaDeLaOrden("abono", SyncIntentTypes.PAY_CASH, SyncIntentEntity.STATUS_REJECTED, 40_000),
        )
        try {
            assertFalse(mesa.preparePagar())
            assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)
            assertEquals(MESA_COBRO_POR_REVISAR, mesa.blockedNotice.value)
            verify(exactly = 0) { sincronizador.syncNow() }
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 un PAY_CASH retenido ofrece revision aun si dice PENDING`() = runTest {
        val mesa = mesa()
        coEvery { outbox.trabajoSinResolverDeLaOrden(venue, setOf(idCuenta)) } returns
            TrabajoSinResolver(1, 0, setOf(SyncIntentTypes.PAY_CASH), 40_000)
        coEvery { outbox.filasSinResolverDeLaOrden(venue, setOf(idCuenta)) } returns listOf(
            FilaDeLaOrden("abono", SyncIntentTypes.PAY_CASH, SyncIntentEntity.STATUS_PENDING, 40_000, requiereRevision = true),
        )
        try {
            assertFalse(mesa.preparePagar())
            assertEquals(MESA_COBRO_POR_REVISAR, mesa.blockedNotice.value)
            verify(exactly = 0) { sincronizador.syncNow() }
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 el efectivo fallido, retenido o en vuelo bloquea ambos caminos y se manda a revision`() = runTest {
        val mesa = mesa()
        val filas = listOf(
            pagoLocal(PaymentSyncStatus.FAILED),
            pagoLocal(PaymentSyncStatus.PENDING, motivo = "PRICE_PROOF_PENDING"),
            pagoLocal(PaymentSyncStatus.EN_VUELO),
        )
        try {
            for (fila in filas) {
                coEvery { pagosLocales.forVenue(venue) } returns listOf(fila)
                assertFalse(mesa.preparePagar())
                assertEquals(MESA_COBRO_POR_REVISAR, mesa.blockedNotice.value)
                assertFalse(mesa.preparePagar(saldoConfirmadoCents = 60_000))
                assertEquals(MESA_COBRO_POR_REVISAR, mesa.blockedNotice.value)
                assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)
            }
            verify(exactly = 0) { sincronizador.syncNow() }
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 preparar saldo confirmado usa ese importe sin GET aun cuando el cheque viejo diga el total`() = runTest {
        val mesa = mesa()
        try {
            mesa.loadCheck()
            advanceUntilIdle()
            assertEquals(100_000, mesa.payableTotalCents)
            coEvery { repository.getOrderDetail(venue, idCuenta) } returns Result.failure(IOException("falló el GET anterior"))
            mesa.loadCheck()
            advanceUntilIdle()
            assertFalse(mesa.chequeAlDia.value)

            assertTrue(mesa.preparePagar(saldoConfirmadoCents = 60_000))
            assertEquals(TableSession.Mode.PAYING, session.current()?.mode)
            assertEquals(60_000, session.current()?.totalCents)
            coVerify(exactly = 2) { repository.getOrderDetail(venue, idCuenta) }
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 con saldo confirmado un pago en la cola impide preparar la siguiente parte`() = runTest {
        val mesa = mesa()
        coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.PENDING))
        try {
            assertFalse(mesa.preparePagar(saldoConfirmadoCents = 60_000))
            assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)
            assertEquals("Esperando que suba el pago anterior", mesa.blockedNotice.value)
            verify(exactly = 1) { sincronizador.syncNow() }
            coVerify(exactly = 0) { repository.getOrderDetail(any(), any()) }
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 sin conexion la cola provisional conserva el cobro del resto`() = runTest {
        conectada.value = false
        val mesa = mesa(provisional = true)
        try {
            assertTrue(mesa.preparePagar())
            assertEquals(TableSession.Mode.PAYING, session.current()?.mode)
            assertEquals(60_000, session.current()?.totalCents)
            coVerify(exactly = 0) { repository.getOrderDetail(any(), any()) }
        } finally { mesa.viewModelScope.cancel() }
    }

    /** hz:14c40593:D14: [mesa] leída con internet que se queda sin él y ya no se puede releer. */
    private fun TestScope.seCaeElInternet(mesa: TableOrderViewModel) {
        mesa.loadCheck()
        advanceUntilIdle()
        conectada.value = false
        coEvery { repository.getOrderDetail(venue, idCuenta) } returns Result.failure(IOException("sin red"))
        mesa.loadCheck()
        advanceUntilIdle()
    }

    @Test fun `D14 el aviso que salio sin internet se quita al subir el pago y se cobra el resto`() = runTest {
        val mesa = mesa()
        try {
            seCaeElInternet(mesa)
            coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.PENDING))
            assertFalse(mesa.preparePagar())
            assertEquals(MESA_COBRO_SIN_SINCRONIZAR, mesa.blockedNotice.value)
            advanceUntilIdle()

            conectada.value = true
            coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.SYNCED))
            coEvery { repository.getOrderDetail(venue, idCuenta) } returns Result.success(cuenta(100_000, 40_000))
            cambiosEnCola.emit(setOf("pending_payments"))
            advanceUntilIdle()
            assertNull("nadie volvió a tocar Pagar", mesa.blockedNotice.value)
            assertTrue(mesa.preparePagar())
            assertEquals(60_000, session.current()?.totalCents)
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `D14 sin internet un cobro rechazado se sigue mandando a revisar aunque otro espere a subir`() = runTest {
        val mesa = mesa()
        try {
            seCaeElInternet(mesa)
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns
                TrabajoSinResolver(1, 1, setOf(SyncIntentTypes.PAY_CASH), 0, cobroRechazado = true)
            coEvery { pagosLocales.forVenue(venue) } returns listOf(pagoLocal(PaymentSyncStatus.PENDING))
            assertFalse(mesa.preparePagar())
            assertEquals(MESA_COBRO_POR_REVISAR, mesa.blockedNotice.value)
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 en Dividir la relectura despues del recibo incluye una nueva ronda`() = runTest {
        val mesa = mesa()
        try {
            mesa.loadCheck()
            advanceUntilIdle()
            prepararPagoDeMesa(mesa, mesa.cobroDeLaMesa::abrir)
            val primera = requireNotNull(mesa.cobroDeLaMesa.apertura)
            mesa.registrarAbonoLegacy(PaymentCompletion("CUSTOMAMOUNT", 60_000, orderId = idCuenta))

            coEvery { repository.getOrderDetail(venue, idCuenta) } returns Result.success(cuenta(110_000, 40_000))
            mesa.cerrarCobroDeMesa()
            advanceUntilIdle()
            assertFalse(mesa.cobroDeLaMesa.abierto)
            assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)

            var semilla: Int? = null
            prepararPagoDeMesa(mesa) {
                semilla = session.current()?.totalCents
                mesa.cobroDeLaMesa.abrir()
            }
            assertEquals(70_000, semilla)
            assertNotEquals(primera, requireNotNull(mesa.cobroDeLaMesa.apertura))
            coVerify(exactly = 2) { repository.getOrderDetail(venue, idCuenta) }
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 despues de una X espera la relectura y da una apertura nueva por el mismo saldo`() = runTest {
        val mesa = mesa()
        try {
            mesa.loadCheck()
            advanceUntilIdle()
            prepararPagoDeMesa(mesa, mesa.cobroDeLaMesa::abrir)
            val primera = requireNotNull(mesa.cobroDeLaMesa.apertura)
            coEvery { repository.getOrderDetail(venue, idCuenta) } returns Result.failure(IOException("sin respuesta"))
            mesa.cerrarCobroDeMesa()
            advanceUntilIdle()
            assertFalse(mesa.cobroDeLaMesa.abierto)
            assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)

            var reabierta: String? = null
            prepararPagoDeMesa(mesa) { reabierta = "abierta con una cuenta vieja" }
            assertNull(reabierta)

            coEvery { repository.getOrderDetail(venue, idCuenta) } returns Result.success(cuenta())
            mesa.loadCheck()
            advanceUntilIdle()
            prepararPagoDeMesa(mesa, mesa.cobroDeLaMesa::abrir)
            assertTrue(mesa.cobroDeLaMesa.abierto)
            assertNotEquals(primera, requireNotNull(mesa.cobroDeLaMesa.apertura))
            assertEquals(100_000, session.current()?.totalCents)
        } finally { mesa.viewModelScope.cancel() }
    }

    @Test fun `P1 una apertura nueva reinicia el flujo sin que cambie el importe`() {
        val ruta = "src/main/java/com/avoqado/pos/payment/presentation/PaymentFlowScreen.kt"
        val fuente = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, ruta), File(it, "app/$ruta")) }
            .first { it.isFile }.readText()
        val inicio = fuente.substringAfter("val aperturaDelCobro").substringBefore("viewModel.startPaymentFlow(")
        assertTrue(
            "Si sólo cambia la apertura, el efecto tiene que iniciar el nuevo flujo",
            Regex("""LaunchedEffect\([^)]*\baperturaDelCobro\b""").containsMatchIn(inicio),
        )
    }

    @Test fun `P1 la parte siguiente pide saldo confirmado y positivo`() {
        val parte = PaymentCompletion(splitType = "CUSTOMAMOUNT", remainingBalanceCents = 60_000)
        assertEquals(PasoTrasCobrar.Cerrar, siguientePasoTrasCobrar(null))
        assertEquals(PasoTrasCobrar.Cerrar, siguientePasoTrasCobrar(parte))
        assertEquals(PasoTrasCobrar.SiguienteParte(60_000), siguientePasoTrasCobrar(parte.copy(saldoConfirmado = true)))
        assertEquals(PasoTrasCobrar.Salir, siguientePasoTrasCobrar(parte.copy(saldoConfirmado = true, remainingBalanceCents = 0)))
        assertEquals(PasoTrasCobrar.Salir, siguientePasoTrasCobrar(parte.copy(saldoConfirmado = false)))
        assertEquals(PasoTrasCobrar.Salir, siguientePasoTrasCobrar(parte.copy(saldoConfirmado = true, parteEnCola = "pago")))
        assertEquals(PasoTrasCobrar.Salir, siguientePasoTrasCobrar(parte.copy(saldoConfirmado = true, colaDelCobro = ColaDelCobro.Outbox("intent"))))
    }

    @Test fun `P1 un saldo confirmado abre una vez la misma orden despues de revisar sus colas`() = runTest {
        val mesa = mesa()
        val inicioLecturaDeCola = CompletableDeferred<Unit>()
        val consultaCola = CompletableDeferred<Unit>()
        try {
            mesa.loadCheck()
            advanceUntilIdle()
            clearMocks(outbox, answers = false)
            val entradasOriginales = session.entradasActuales()
            val cobro = mesa.cobroDeLaMesa
            cobro.abrir()
            val primera = cobro.apertura
            val pago = PaymentCompletion("CUSTOMAMOUNT", 60_000, orderId = idCuenta, saldoConfirmado = true)
            cobro.ultimoPago = pago
            coEvery { pagosLocales.forVenue(venue) } coAnswers {
                inicioLecturaDeCola.complete(Unit)
                consultaCola.await()
                emptyList()
            }

            continuarPagoMixtoDeMesa(mesa, primera, pago)
            runCurrent()
            assertTrue(inicioLecturaDeCola.isCompleted)
            assertEquals(primera, mesa.cobroDeLaMesa.apertura)
            assertEquals(pago, mesa.cobroDeLaMesa.ultimoPago)

            consultaCola.complete(Unit)
            advanceUntilIdle()
            assertEquals(idCuenta, session.current()?.orderId)
            assertEquals(60_000, session.current()?.totalCents)
            assertEquals(60_000, mesa.cobroDeLaMesa.semillaCents)
            assertNotEquals(primera, mesa.cobroDeLaMesa.apertura)
            assertTrue(mesa.cobroDeLaMesa.continuacionDePagoMixto)
            assertNull(mesa.cobroDeLaMesa.ultimoPago)
            continuarPagoMixtoDeMesa(mesa, primera, pago)
            runCurrent()
            assertEquals(entradasOriginales + 1, session.entradasActuales())
            coVerify(exactly = 1) { outbox.trabajoSinResolverDeLaOrden(venue, setOf(idCuenta)) }
        } finally {
            consultaCola.complete(Unit)
            mesa.viewModelScope.cancel()
        }
    }
}
