package com.avoqado.pos.tables

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.lan.Apertura
import com.avoqado.pos.core.data.lan.LanHubService
import com.avoqado.pos.core.data.lan.LeaseOutcome
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.EnviadoConAutorizacion
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.EfectivoDelPedido
import com.avoqado.pos.tables.data.Aplicado
import com.avoqado.pos.tables.data.ApiFuenteDeVersiones
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.FloorPlanRepository
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.domain.CUENTA_CAMBIO_DE_LUGAR
import com.avoqado.pos.tables.domain.NO_SE_PUDO_CONFIRMAR
import com.avoqado.pos.tables.domain.ORDER_MOVED
import com.avoqado.pos.tables.presentation.FUSIONAR_COBRO_SIN_SINCRONIZAR
import com.avoqado.pos.tables.presentation.TableActionState
import com.avoqado.pos.tables.presentation.TablesViewModel
import com.avoqado.pos.tables.presentation.avisoDeLote
import com.avoqado.pos.tables.presentation.textoDeCortesiaLote
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.nio.file.Files

/**
 * hz:a3cf9914:D28: en el plano de mesas, lo que se mandó con el PIN del gerente y perdió la respuesta dice en gris «No se pudo
 * confirmar. Revisa la cuenta» y recarga el plano; nunca se encola ni se pinta como fallo. Un fallo real (rechazo del SERVIDOR) gana
 * en los lotes (Dudas #8). No hay bandera: cada aviso lo decide el resultado de SU operación (r5 #2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlanoSinConfirmarTest {
    @get:Rule val main = MainDispatcherRule()

    private val venue = "v-d28"
    private val repository = mockk<TableServiceRepository>(relaxed = true).escribeConLaCola()
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val session = TableSession()
    private val drafts = TableRoundDraftStore(Files.createTempDirectory("plano-sin-confirmar").toFile())
    private val cola = mockk<CashPaymentRepository>()
    private val efectivo = mutableMapOf<String, EfectivoDelPedido>()

    private val libre = DiningTable(id = "t7", number = "7", areaName = "Salón")
    private val mesa1 = DiningTable("t1", "1", status = "OCCUPIED", openOrders = listOf(OpenCheckSummary("o1", "1-1", total = 100.0)))
    private val mesa2 = DiningTable("t2", "2", status = "OCCUPIED", openOrders = listOf(OpenCheckSummary("o2", "2-1", total = 100.0)))
    private val destino = DiningTable("t-b", "8", status = "OCCUPIED", openOrders = listOf(OpenCheckSummary("order-B", "B-1", total = 100.0)))
    private val origen = DiningTable("t-a", "9", status = "OCCUPIED", openOrders = listOf(
        OpenCheckSummary("order-A", "A-1", total = 100.0),
        OpenCheckSummary("order-C", "C-1", total = 30.0),
        OpenCheckSummary("order-D", "D-1", total = 20.0),
    ))

    private fun marcada(): IOException = IOException("unexpected end of stream").apply { addSuppressed(EnviadoConAutorizacion) }
    private fun rechazo(): HttpException =
        HttpException(Response.error<Any>(409, """{"code":"$ORDER_MOVED","message":"x"}""".toResponseBody()))

    private fun vm(): TablesViewModel {
        every { repository.tables } returns MutableStateFlow(listOf(libre, mesa1, mesa2, destino, origen))
        every { repository.isLoading } returns MutableStateFlow(false)
        every { outbox.nextLocalFolio(venue) } returns "LOCAL-001"
        coEvery { cola.efectivoDelPedido(any()) } answers { efectivo[firstArg()] ?: EfectivoDelPedido.NINGUNO }
        val hub = mockk<LanHubService>(relaxed = true)
        every { hub.abrirApertura(any(), any(), any()) } answers { Apertura("ap-1", firstArg(), secondArg(), thirdArg(), venue, 0L) }
        coEvery { hub.esperarApertura(any(), any(), any()) } returns LeaseOutcome.NoHub
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns venue
        return TablesViewModel(repository, mockk(relaxed = true), session, mockk(relaxed = true), storage, outbox, hub,
            FloorPlanRepository(mockk(relaxed = true), mockk(relaxed = true)), mockk(relaxed = true),
            mockk<ApiFuenteDeVersiones>(relaxed = true), mockk(relaxed = true), efectivoEnColaDeCobros = cola, draftStore = drafts)
            .also { it.discoParaFusionar = kotlin.coroutines.EmptyCoroutineContext }
    }

    private fun TablesViewModel.gris(): Boolean =
        actionMessage.value == NO_SE_PUDO_CONFIRMAR && actionEsAviso.value && !actionIsError.value

    @Test fun `abrir mesa con PIN que pierde la respuesta - gris, recarga el plano y no se abre sin red`() = runTest {
        every { repository.abrirComoVisitaNueva(venue, "t7") } returns false
        coEvery { repository.openTable(venue, "t7", 2) } answers { Result.failure(marcada()) }
        val subject = vm()
        try {
            var listas = 0
            subject.openTableAndStartOrdering(libre, 2) { listas++ }
            advanceUntilIdle()
            assertEquals("no entra a la mesa", 0, listas)
            assertEquals(TableActionState.Idle, subject.actionState.value)
            assertTrue("aviso gris (fue ${subject.actionMessage.value})", subject.gris())
            coVerify(exactly = 1) { repository.refresh(venue) }
            coVerify(exactly = 0) { outbox.enqueue(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
            assertNull("ninguna mesa abierta sin red", session.current())
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `cortesia de un articulo con PIN que pierde la respuesta - gris y recarga`() = runTest {
        coEvery { repository.compItem(any(), any(), any(), any(), any()) } answers { Result.failure(marcada()) }
        val subject = vm()
        try {
            subject.compItem(mesa1, "i1", "quemado")
            advanceUntilIdle()
            assertEquals(TableActionState.Idle, subject.actionState.value)
            assertTrue(subject.gris())
            coVerify(atLeast = 1) { repository.refresh(venue) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `lote de cortesia - una bien y otra sin confirmar - gris y no cuenta como fallida`() = runTest {
        coEvery { repository.compWholeOrder(venue, "o1", any()) } returns Result.success(Aplicado.AHORA)
        coEvery { repository.compWholeOrder(venue, "o2", any()) } answers { Result.failure(marcada()) }
        val subject = vm()
        try {
            var sinConfirmar: Throwable? = null
            var resultado: Pair<Int, Int>? = null
            subject.bulkCortesia(listOf(mesa1, mesa2), "cumpleaños", alNoConfirmar = { sinConfirmar = it }) { ok, fail, _ -> resultado = ok to fail }
            advanceUntilIdle()
            assertEquals(1 to 0, resultado)
            subject.avisoDeLote("1 cuenta de cortesía", resultado!!.second, 0, sinConfirmar)
            advanceUntilIdle()
            assertTrue("aviso gris (fue ${subject.actionMessage.value})", subject.gris())
            coVerify(atLeast = 2) { repository.refresh(venue) } // la del lote y la del aviso
        } finally { subject.viewModelScope.cancel() }
    }

    /** hz:95925cb6:D2: sin red las dos cortesías quedan en la cola; el plano decía «2 cuentas de cortesía» con palomita. */
    @Test fun `lote de cortesia sin red - se cuenta en la cola y el aviso sale gris, no como cortesia dada`() = runTest {
        coEvery { repository.compWholeOrder(venue, any(), any()) } returns Result.success(Aplicado.AL_SINCRONIZAR)
        val subject = vm()
        try {
            var enCola = -1
            var resultado: Pair<Int, Int>? = null
            subject.bulkCortesia(listOf(mesa1, mesa2), "cumpleaños", alEncolar = { enCola = it }) { ok, fail, _ -> resultado = ok to fail }
            advanceUntilIdle()
            assertEquals(2, enCola)
            assertEquals(0 to 0, resultado)
            subject.avisoDeLote(textoDeCortesiaLote(0, enCola, 0), 0, enCola, null)
            assertEquals("2 se aplicarán al sincronizar", subject.actionMessage.value)
            assertTrue("gris", subject.actionEsAviso.value)
            assertFalse(subject.actionIsError.value)
        } finally { subject.viewModelScope.cancel() }
    }

    /** hz:95925cb6:D16: con el SERVIDOR colgado el plano se veía normal y el mesero repetía la cortesía. */
    @Test fun `lote con el servidor colgado - dice Procesando y no corre otro, y su aviso no espera a releer el plano`() = runTest {
        val primera = CompletableDeferred<Result<Aplicado>>()
        val segunda = CompletableDeferred<Result<Aplicado>>()
        coEvery { repository.compWholeOrder(venue, "o1", any()) } coAnswers { primera.await() }
        coEvery { repository.compWholeOrder(venue, "o2", any()) } coAnswers { segunda.await() }
        coEvery { repository.refresh(venue) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        val subject = vm()
        try {
            var enCola = -1
            var resultado: Pair<Int, Int>? = null
            assertNull(subject.loteEnCurso.value)
            subject.bulkCortesia(listOf(mesa1, mesa2), "cumpleaños", alEncolar = { enCola = it }) { ok, fail, _ -> resultado = ok to fail }
            runCurrent()
            assertEquals("Procesando 1 de 2…", subject.loteEnCurso.value)
            subject.bulkCortesia(listOf(mesa1), "otra vez") { _, _, _ -> error("no corre un segundo lote") }
            subject.bulkAsignar(listOf(mesa1), "s-2") { _, _, _ -> error("no corre un segundo lote") }
            runCurrent()
            coVerify(exactly = 1) { repository.compWholeOrder(venue, "o1", any()) }
            coVerify(exactly = 0) { repository.assignOrder(any(), any(), any()) }
            primera.complete(Result.success(Aplicado.AL_SINCRONIZAR)); runCurrent()
            assertEquals("Procesando 2 de 2…", subject.loteEnCurso.value)
            segunda.complete(Result.success(Aplicado.AL_SINCRONIZAR)); runCurrent()
            assertEquals("el aviso sale aunque releer el plano tampoco conteste", 0 to 0, resultado)
            assertEquals(2, enCola)
            assertNull(subject.loteEnCurso.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `mover una cuenta dice Procesando sin conteo y se apaga aunque falle`() = runTest {
        val movida = CompletableDeferred<Result<Aplicado>>()
        coEvery { repository.moveOrder(venue, "o1", "t7") } coAnswers { movida.await() }
        val subject = vm()
        try {
            subject.bulkMover(mesa1, "t7") { _, _ -> }
            runCurrent()
            assertEquals("Procesando…", subject.loteEnCurso.value)
            movida.complete(Result.failure(rechazo())); advanceUntilIdle()
            assertNull(subject.loteEnCurso.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `el texto de la cortesia en lote no cuenta lo encolado como cortesia dada`() {
        assertEquals("3 cuentas de cortesía", textoDeCortesiaLote(3, 0, 0))
        assertEquals("1 cuenta de cortesía, 1 se aplicará al sincronizar, 1 falló", textoDeCortesiaLote(1, 1, 1))
        assertEquals("0 cuentas de cortesía, 1 falló", textoDeCortesiaLote(0, 0, 1))
    }

    @Test fun `anular en lote - un rechazo y una sin confirmar - gana el rechazo en rojo con su motivo`() = runTest {
        coEvery { repository.cancelOrder(venue, "o1", any(), any()) } answers { Result.failure(rechazo()) }
        coEvery { repository.cancelOrder(venue, "o2", any(), any()) } answers { Result.failure(marcada()) }
        val subject = vm()
        try {
            var sinConfirmar: Throwable? = null
            var resultado: Triple<Int, Int, String?>? = null
            subject.bulkAnular(listOf(mesa1, mesa2), "error", alNoConfirmar = { sinConfirmar = it }) { ok, fail, motivo ->
                resultado = Triple(ok, fail, motivo)
            }
            advanceUntilIdle()
            assertEquals(Triple(0, 1, CUENTA_CAMBIO_DE_LUGAR), resultado)
            subject.avisoDeLote("No se canceló 1 cuenta", resultado!!.second, 0, sinConfirmar, resultado!!.third)
            assertTrue(subject.actionIsError.value)
            assertEquals(CUENTA_CAMBIO_DE_LUGAR, subject.actionHint.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `unir - la primera sin confirmar y la segunda con abono - rojo por el abono y la primera no cuenta como fallida`() = runTest {
        coEvery { repository.mergeOrders(venue, "order-B", "order-A", any()) } answers {
            efectivo["order-C"] = EfectivoDelPedido.EN_COLA // a media unión, la cajera le abona a C
            Result.failure(marcada())
        }
        val subject = vm()
        try {
            var resultado: Triple<Int, Int, String?>? = null
            subject.bulkUnir(destino, listOf(origen)) { ok, fail, err -> resultado = Triple(ok, fail, err) }
            advanceUntilIdle()
            assertEquals("C y D no se unieron; A quedó sin confirmar", Triple(0, 2, FUSIONAR_COBRO_SIN_SINCRONIZAR), resultado)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `mover con PIN que pierde la respuesta - entrega la causa antes de su onDone`() = runTest {
        coEvery { repository.moveOrder(venue, "o1", "t7") } answers { Result.failure(marcada()) }
        val subject = vm()
        try {
            val orden = mutableListOf<String>()
            var sinConfirmar: Throwable? = null
            subject.bulkMover(mesa1, "t7", alNoConfirmar = { sinConfirmar = it; orden += "causa" }) { ok, msg ->
                orden += "onDone"
                if (!ok) subject.showError(msg, causa = sinConfirmar)
            }
            advanceUntilIdle()
            assertEquals(listOf("causa", "onDone"), orden)
            assertTrue(subject.gris())
        } finally { subject.viewModelScope.cancel() }
    }

    /** hz:dcc82294:D6 (auditoría r5 #8): iban en un solo mensaje, y al subir el cambio se quitaba completo. */
    @Test fun `la apertura rechazada va sola - que suba un cambio de otra mesa no se la lleva`() = runTest {
        val apertura = requireNotNull(com.avoqado.pos.tables.domain.avisoDeAperturasRechazadas(listOf("«Mesa 5»")))
        every { repository.tomarAvisoDeAperturasRechazadas(any()) } returnsMany listOf(apertura, null)
        session.avisos.dejar(com.avoqado.pos.tables.data.AvisosDeMesa.Aviso("Mesa 1: se aplicará", com.avoqado.pos.tables.data.AvisosDeMesa.Tipo.EN_LA_COLA, venue, "o1", null, "fila-1"))
        session.avisos.dejar(com.avoqado.pos.tables.data.AvisosDeMesa.Aviso("Mesa 2: ya está pagada", com.avoqado.pos.tables.data.AvisosDeMesa.Tipo.RECHAZO, venue, "o2"))
        val subject = vm()
        try {
            subject.startPolling(); runCurrent(); subject.stopPolling()
            session.avisos.seResolvio("fila-1")
            subject.startPolling(); runCurrent(); subject.stopPolling()
            assertEquals(apertura.first to apertura.second, subject.actionMessage.value to subject.actionHint.value)
            subject.consumeActionMessage()
            assertEquals("Mesa 2: ya está pagada", subject.actionMessage.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `r5 2 - otro aviso mientras se recarga sale rojo, luego el gris, luego un fallo real en rojo`() = runTest {
        val retenido = CompletableDeferred<Unit>()
        coEvery { repository.refresh(any()) } coAnswers { retenido.await(); Result.success(emptyList()) }
        coEvery { repository.mergeOrders(venue, "order-B", "order-A", any()) } answers { Result.failure(marcada()) }
        coEvery { repository.mergeOrders(venue, "order-B", "order-C", any()) } returns Result.success(Aplicado.AHORA)
        coEvery { repository.mergeOrders(venue, "order-B", "order-D", any()) } returns Result.success(Aplicado.AHORA)
        val aviso = requireNotNull(com.avoqado.pos.tables.domain.avisoDeAperturasRechazadas(listOf("«Mesa 5»")))
        every { repository.tomarAvisoDeAperturasRechazadas(any()) } returnsMany listOf(aviso, null)
        val subject = vm()
        try {
            var sinConfirmar: Throwable? = null
            var resultado: Triple<Int, Int, String?>? = null
            subject.bulkUnir(destino, listOf(origen), alNoConfirmar = { sinConfirmar = it }) { ok, fail, err ->
                resultado = Triple(ok, fail, err)
                subject.avisoDeLote("Cuentas unidas", fail, 0, sinConfirmar, err)
            }
            runCurrent()
            assertNull("el lote sigue recargando", resultado)

            // Otro aviso llega mientras tanto: sale en rojo con su texto y su «qué hacer».
            subject.startPolling(); subject.stopPolling()
            runCurrent()
            assertTrue(subject.actionIsError.value)
            assertEquals(aviso.first, subject.actionMessage.value)
            assertEquals(aviso.second, subject.actionHint.value)

            // Termina la recarga: el lote dice su gris.
            retenido.complete(Unit)
            runCurrent()
            assertEquals(Triple(2, 0, null), resultado)
            assertTrue("aviso gris (fue ${subject.actionMessage.value})", subject.gris())

            // Un fallo real después: rojo, sin bandera que lo apague.
            coEvery { repository.compWholeOrder(any(), any(), any()) } answers { Result.failure(rechazo()) }
            var cortesia: Pair<Int, Int>? = null
            var sinConfirmarCortesia: Throwable? = null
            subject.bulkCortesia(listOf(mesa1), "x", alNoConfirmar = { sinConfirmarCortesia = it }) { ok, fail, _ -> cortesia = ok to fail }
            runCurrent()
            assertEquals(0 to 1, cortesia)
            subject.avisoDeLote("No se dio de cortesía", cortesia!!.second, 0, sinConfirmarCortesia)
            runCurrent()
            assertTrue(subject.actionIsError.value)
            assertFalse(subject.actionEsAviso.value)
        } finally { subject.viewModelScope.cancel() }
    }
}
