package com.avoqado.pos.tables.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.EnviadoConAutorizacion
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.Aplicado
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.domain.NO_SE_PUDO_CONFIRMAR
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * D14 (hz:87f4b879:D14): en la cuenta de la mesa, «Sin conexión… necesita internet» es un estado normal (regla «todo funciona sin
 * red»), no un fallo: se dice en gris con el wifi, nunca con la ✕ roja de [TableOrderViewModel.showError].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TableOrderAvisoSinRedTest {

    @get:Rule
    val main = MainDispatcherRule()

    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val syncOutbox = mockk<SyncOutbox>(relaxed = true)
    private val tableSession = TableSession()
    private val enLinea = MutableStateFlow(false)

    private fun vm(permisos: List<String> = emptyList()): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) } returns Result.success(Aplicado.AHORA)
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IllegalStateException("sin detalle en esta prueba"))
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        every { syncOutbox.acks } returns MutableSharedFlow()
        every { syncOutbox.pendingCount } returns MutableStateFlow(0)
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns enLinea
        val printConfig = mockk<PrintConfigRepository>(relaxed = true)
        every { printConfig.getCurrentConfig() } returns PrintConfig()
        tableSession.start(
            TableSession.Active(
                tableId = "t1", tableNumber = "5", areaName = null, orderId = "o1", orderNumber = "ORD-1",
                version = 3, totalCents = 0, mode = TableSession.Mode.ORDERING,
            ),
        )
        return TableOrderViewModel(
            repository = repository, tableSession = tableSession, printConfigRepository = printConfig,
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true),
            secureStorage = mockk<SecureStorage>(relaxed = true).also {
                every { it.venueId } returns "venue-1"
                every { it.venuePermissions } returns permisos
            },
            syncOutbox = syncOutbox, productsRepository = mockk(relaxed = true), connectivityMonitor = connectivity,
            timeEntryRepository = mockk(relaxed = true), comandaDispatcher = mockk(relaxed = true),
            comandasPendientesStore = mockk(relaxed = true),
            draftStore = TableRoundDraftStore(java.nio.file.Files.createTempDirectory("aviso-sin-red").toFile()),
        )
    }

    /** Lo que pinta la pantalla: gris con el wifi sólo mientras el mensaje es el del aviso de sin red. */
    private fun sinRed(s: TableOrderViewModel) = s.actionMessage.value != null && s.actionMessage.value == s.mensajeSinRed.value

    @Test
    fun `descuento que pide aprobacion sin red - aviso gris con el wifi, no la cruz roja, y no se manda nada`() = runTest {
        val s = vm()
        advanceUntilIdle()
        s.applyDiscount("d-gerente", pideAprobacion = true)
        advanceUntilIdle()

        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED_MESA, s.actionMessage.value)
        assertTrue(sinRed(s))
        assertFalse(s.actionIsError.value)
        coVerify(exactly = 0) { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `D6 descuento del catalogo sin Aplicar descuentos y sin red - aviso gris, no se encola ni se manda`() = runTest {
        val s = vm()
        advanceUntilIdle()
        s.applyDiscount("d-10")
        advanceUntilIdle()

        assertEquals(DESCUENTO_MANUAL_CON_PIN_SIN_RED_MESA, s.actionMessage.value)
        assertTrue(sinRed(s))
        coVerify(exactly = 0) { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `D6 en linea sin el permiso - va al SERVIDOR sin cola (su 403 abre el PIN) - con el permiso, con cola como hoy`() = runTest {
        enLinea.value = true
        val sinPermiso = vm()
        advanceUntilIdle()
        sinPermiso.applyDiscount("d-10")
        advanceUntilIdle()
        coVerify(exactly = 1) { repository.applyOrderDiscount("venue-1", "o1", "d-10", true, null, any()) }

        val conPermiso = vm(permisos = listOf("discounts:apply"))
        advanceUntilIdle()
        conPermiso.applyDiscount("d-10")
        advanceUntilIdle()
        coVerify(exactly = 1) { repository.applyOrderDiscount("venue-1", "o1", "d-10", false, null, any()) }
    }

    /** hz:95925cb6:D12: sin red quedan en la cola; la cuenta decía «Descuento aplicado» y «Cobro por servicio aplicado» con palomita. */
    @Test
    fun `descuento y cobro por servicio que quedan en la cola - Se aplicara al sincronizar en gris, en linea como siempre`() = runTest {
        val s = vm(permisos = listOf("discounts:apply"))
        relecturaSinRed()
        for ((quedo, gris) in listOf(Aplicado.AL_SINCRONIZAR to true, Aplicado.AHORA to false)) {
            coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) } returns Result.success(quedo)
            coEvery { repository.applyServiceCharge(any(), any(), any()) } returns Result.success(quedo)
            for ((hecho, accion) in listOf<Pair<String, () -> Unit>>(
                "Descuento aplicado" to { s.applyDiscount("d-10") },
                "Cobro por servicio aplicado" to { s.applyServiceCharge("sc-1") },
            )) {
                advanceUntilIdle()
                accion()
                advanceUntilIdle()
                assertEquals(if (gris) SE_APLICARA_AL_SINCRONIZAR else hecho, s.actionMessage.value)
                assertEquals("gris con el wifi ($hecho, $quedo)", gris, sinRed(s))
                assertFalse(s.actionIsError.value)
            }
        }
    }

    @Test
    fun `lo que necesita internet en la mesa (requireOnline) - tambien en gris`() = runTest {
        val s = vm()
        advanceUntilIdle()
        s.removeDiscount("od-1")
        advanceUntilIdle()

        assertTrue(s.actionMessage.value!!.startsWith("Sin conexión"))
        assertTrue(sinRed(s))
        assertFalse(s.actionIsError.value)
    }

    @Test
    fun `un fallo de verdad despues del aviso sin red vuelve a ser rojo, y un exito no hereda el gris`() = runTest {
        val s = vm()
        advanceUntilIdle()
        s.removeDiscount("od-1")
        s.showError("No se pudo aplicar el descuento")
        assertTrue(s.actionIsError.value)
        assertFalse(sinRed(s))

        s.removeDiscount("od-1")
        s.showMessage("Descuento aplicado")
        assertFalse(s.actionIsError.value)
        assertFalse(sinRed(s))

        // Al cerrarse el aviso gris, el siguiente mensaje (que muchas acciones escriben directo) no hereda el wifi.
        s.removeDiscount("od-1")
        assertTrue(sinRed(s))
        s.consumeActionMessage()
        assertFalse(sinRed(s))
    }

    @Test
    fun `Codex r2 #2 - un exito que se escribe directo mientras esta el aviso gris no hereda el wifi`() = runTest {
        val s = vm()
        advanceUntilIdle()
        s.removeDiscount("od-1")
        assertTrue(sinRed(s))

        s.clearPending() // escribe «Artículos sin enviar borrados» directo, sin pasar por showMessage
        assertEquals("Productos sin enviar borrados", s.actionMessage.value)
        assertFalse(sinRed(s))
        assertFalse(s.actionIsError.value)
    }

    // MARK: - hz:a3cf9914:D28: lo que se mandó con el PIN y perdió la respuesta

    private fun marcada(): java.io.IOException =
        java.io.IOException("unexpected end of stream").apply { addSuppressed(EnviadoConAutorizacion) }

    /** La relectura de la cuenta no contesta (sin red): no pinta su propio «No se pudo actualizar la cuenta» encima del aviso. */
    private fun relecturaSinRed() {
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(java.io.IOException("sin red en esta prueba"))
    }

    @Test
    fun `D28 cortesia de la cuenta con PIN que pierde la respuesta - gris, no la cruz roja, y relee la cuenta`() = runTest {
        enLinea.value = true
        coEvery { repository.compWholeOrder(any(), any(), any(), any()) } answers { Result.failure(marcada()) }
        val s = vm()
        relecturaSinRed()
        advanceUntilIdle()
        s.compWholeCheck("cumpleaños")
        advanceUntilIdle()

        assertEquals(NO_SE_PUDO_CONFIRMAR, s.actionMessage.value)
        assertTrue(sinRed(s))
        assertFalse(s.actionIsError.value)
        coVerify(atLeast = 2) { repository.getOrderDetail(any(), any()) }
    }

    /** hz:95925cb6:D2: encolada sin red no es «Cuenta de cortesía»: gris. Con la respuesta del SERVIDOR, el verde de siempre. */
    @Test
    fun `cortesia de la cuenta sin red - gris Se aplicara al sincronizar - y en linea el verde de siempre`() = runTest {
        coEvery { repository.compWholeOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR)
        val s = vm()
        relecturaSinRed()
        advanceUntilIdle()
        s.compWholeCheck("cumpleaños")
        advanceUntilIdle()
        assertEquals(com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR, s.actionMessage.value)
        assertTrue(sinRed(s))
        assertFalse(s.actionIsError.value)

        coEvery { repository.compWholeOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        s.compWholeCheck("cumpleaños")
        advanceUntilIdle()
        assertEquals("Cuenta de cortesía — cumpleaños", s.actionMessage.value)
        assertFalse(sinRed(s))
    }

    @Test
    fun `D28 cortesia de UN articulo con PIN que pierde la respuesta - gris, no la cruz roja, y relee la cuenta`() = runTest {
        enLinea.value = true
        coEvery { repository.compItem(any(), any(), any(), any(), any()) } answers { Result.failure(marcada()) }
        val s = vm()
        relecturaSinRed()
        advanceUntilIdle()
        s.compSentItem("i1", "cumpleaños")
        advanceUntilIdle()

        assertEquals(NO_SE_PUDO_CONFIRMAR, s.actionMessage.value)
        assertTrue(sinRed(s))
        assertFalse(s.actionIsError.value)
        coVerify(atLeast = 2) { repository.getOrderDetail(any(), any()) }
    }

    @Test
    fun `D28 cortesia de UN articulo que falla sin la marca - rojo con su texto, como hoy`() = runTest {
        enLinea.value = true
        coEvery { repository.compItem(any(), any(), any(), any(), any()) } answers { Result.failure(IllegalStateException("El artículo ya es cortesía")) }
        val s = vm()
        relecturaSinRed()
        advanceUntilIdle()
        s.compSentItem("i1", "cumpleaños")
        advanceUntilIdle()

        assertEquals("El artículo ya es cortesía", s.actionMessage.value)
        assertTrue(s.actionIsError.value)
        assertFalse(sinRed(s))
    }

    @Test
    fun `D28 fusionar con PIN que pierde la respuesta - gris antes de recargar, otro aviso sale como siempre y nunca onDone false`() = runTest {
        enLinea.value = true
        val retenido = CompletableDeferred<Unit>()
        coEvery { repository.refresh(any()) } coAnswers { retenido.await(); Result.success(emptyList()) }
        coEvery { repository.mergeOrders(any(), any(), any(), any()) } answers { Result.failure(marcada()) }
        val s = vm()
        relecturaSinRed()
        s.discoParaFusionar = kotlin.coroutines.EmptyCoroutineContext
        runCurrent()
        val respuestas = mutableListOf<Boolean>()
        s.mergeFrom("o2") { ok, _ -> respuestas += ok }
        runCurrent()

        // hz:dcc82294:D6: se dice sin esperar a que el plano se recargue.
        assertEquals(NO_SE_PUDO_CONFIRMAR, s.actionMessage.value)
        assertTrue(sinRed(s))
        assertFalse(s.actionIsError.value)

        s.selectMenu(null) // otro aviso mientras se recarga: sale como siempre
        assertEquals("Catálogo completo", s.actionMessage.value)
        assertFalse(sinRed(s))
        assertFalse(s.actionIsError.value)

        retenido.complete(Unit)
        advanceUntilIdle()
        assertEquals("Catálogo completo", s.actionMessage.value)
        assertEquals("nunca «no se pudo fusionar»", emptyList<Boolean>(), respuestas)
    }

    @Test
    fun `D28 descuento con el PIN del gerente que pierde la respuesta - sigue diciendo su aviso de siempre`() = runTest {
        enLinea.value = true
        every { repository.esFalloDeRed(any()) } returns true
        val s = vm()
        // Después de vm(): vm() deja el descuento en éxito.
        coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) } answers { Result.failure(marcada()) }
        relecturaSinRed()
        advanceUntilIdle()
        s.applyDiscount("d-10")
        advanceUntilIdle()

        assertEquals(DESCUENTO_MANUAL_SIN_RESPUESTA, s.actionMessage.value)
        assertFalse(s.actionIsError.value)
        // D14 (Codex r1 #2): con tope, la cortesía sale en «Aplicados» y los productos conservan su precio. Es el texto que citan las guías.
        assertEquals(
            "Sin conexión: no supimos si el descuento se aplicó. Al volver la red revisa «Aplicados» y los productos " +
                "(una cortesía de toda la cuenta los deja en \$0.00) antes de darlo otra vez.",
            DESCUENTO_MANUAL_SIN_RESPUESTA,
        )
    }
}
