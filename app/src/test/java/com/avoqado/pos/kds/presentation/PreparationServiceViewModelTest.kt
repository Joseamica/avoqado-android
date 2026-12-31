package com.avoqado.pos.kds.presentation

import com.avoqado.pos.core.domain.printing.LetreroDeCocina
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.domain.*
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PreparationServiceViewModelTest {
    @get:Rule val main = MainDispatcherRule()
    @Test fun `offline confirmed cache preserves load more without claiming the server total`() = runTest {
        val repository = mockk<KitchenPreparationRepository>(relaxed = true)
        every { repository.notice } returns MutableStateFlow(null)
        every { repository.negotiated("v") } returns true
        val row = PreparationLine("line", orderId = "order", productName = "Café", quantity = 1, preparation = PreparationCounts(PENDING = 1))
        val page = PreparationPage(1, listOf(row), 132, true, "saved:preparation:v:line", cachedOnly = true)
        coEvery { repository.localPage(any(), any(), any(), any()) } returns null
        coEvery { repository.savedPage(any(), any(), any(), any()) } returns page
        coEvery { repository.page(any(), any(), any(), any()) } returns page
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val outbox = mockk<SyncOutbox>(); every { outbox.acks } returns MutableSharedFlow<SyncAck>()
        val model = PreparationServiceViewModel(repository, storage, outbox)
        try {
            model.open("order"); runCurrent()
            assertEquals(listOf(row), model.state.value.items)
            assertFalse(model.state.value.serverTotalKnown); assertTrue(model.state.value.hasMore)
            model.refresh(more = true); runCurrent()
            coVerify { repository.page("v", "order", page.nextCursor, false) }
        } finally { model.close() }
    }
    /** hz:f9598584:D1: al sincronizar cambia el id de la cuenta; la hoja abierta lee la nueva con su folio. */
    @Test fun `la hoja abierta sigue a la cuenta cuando sincroniza`() = runTest {
        val repository = mockk<KitchenPreparationRepository>(relaxed = true)
        every { repository.notice } returns MutableStateFlow(null)
        every { repository.negotiated("v") } returns true
        fun fila(orden: String) = PreparationLine("line-$orden", orderId = orden, productName = "Café", quantity = 1, preparation = PreparationCounts(HELD = 1))
        coEvery { repository.localPage(any(), any(), any(), any(), any()) } returns null
        coEvery { repository.localPage("v", "L-1", null, false, "84-002") } returns PreparationPage(1, listOf(fila("L-1")), 1, false)
        coEvery { repository.savedPage(any(), any(), any(), any()) } returns null
        coEvery { repository.page("v", "L-1", any(), any()) } returns PreparationPage(1, emptyList(), 0, false)
        coEvery { repository.page("v", "o1", any(), any()) } returns PreparationPage(1, listOf(fila("o1")), 1, false)
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val outbox = mockk<SyncOutbox>(); every { outbox.acks } returns MutableSharedFlow<SyncAck>()
        val model = PreparationServiceViewModel(repository, storage, outbox)
        try {
            model.open("L-1", "84-002"); runCurrent()
            assertEquals(listOf("L-1"), model.state.value.items.map { it.orderId })
            model.open("o1", "ORD-1"); runCurrent()
            assertEquals(listOf("o1"), model.state.value.items.map { it.orderId })
        } finally { model.close() }
    }
    /** hz:9a3fa1e1:D2: «Liberar» y «Enviar urgente» mandan la mesa que se ve al tocar. */
    @Test fun `liberar y enviar urgente llevan la mesa de la cuenta`() = runTest {
        val repository = mockk<KitchenPreparationRepository>(relaxed = true)
        every { repository.notice } returns MutableStateFlow(null)
        every { repository.negotiated("v") } returns true
        val fila = PreparationLine("line", orderId = "o1", productName = "Café", quantity = 1, preparation = PreparationCounts(HELD = 1))
        coEvery { repository.localPage(any(), any(), any(), any(), any()) } returns null
        coEvery { repository.savedPage(any(), any(), any(), any()) } returns null
        coEvery { repository.page(any(), any(), any(), any()) } returns PreparationPage(1, listOf(fila), 1, false)
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val outbox = mockk<SyncOutbox>(); every { outbox.acks } returns MutableSharedFlow<SyncAck>()
        val model = PreparationServiceViewModel(repository, storage, outbox)
        try {
            model.open("o1", "ORD-1"); runCurrent()
            model.act(fila, PreparationAction.RELEASE, 1, null, null, { LetreroDeCocina("Mesa M4", "sin gluten") }); runCurrent()
            model.sendUrgent(setOf(fila.urgencyProductKey), { LetreroDeCocina("Mesa M4", "sin gluten") }) {}; runCurrent()
            for (accion in listOf(PreparationAction.RELEASE, PreparationAction.URGENT))
                coVerify(exactly = 1) { repository.act("v", listOf(fila), accion, 1, null, null, any(), any(), LetreroDeCocina("Mesa M4", "sin gluten")) }
        } finally { model.close() }
    }
    /** hz:15ec4b14:D25 (Codex, código r1): desde Más › «Servicio y entregas» y sin poder leer la cuenta, la hoja no sale como si no tuviera nota. */
    @Test fun `fuera de la mesa la hoja dice su nota, y si no se pudo leer lo dice`() = runTest {
        val cuenta = com.avoqado.pos.core.domain.printing.CuentaDeLaNota("o1", hasta = 2)
        for ((leida, dice) in listOf(com.avoqado.pos.core.domain.printing.NotaDeHoy("sin gluten") to "sin gluten",
            com.avoqado.pos.core.domain.printing.NotaDeHoy(null) to null, null to com.avoqado.pos.core.domain.printing.NOTA_SIN_CONFIRMAR)) {
            val repository = mockk<KitchenPreparationRepository>(relaxed = true)
            every { repository.notice } returns MutableStateFlow(null)
            every { repository.negotiated("v") } returns true
            val fila = PreparationLine("line", orderId = "o1", productName = "Café", quantity = 1, preparation = PreparationCounts(HELD = 1))
            coEvery { repository.localPage(any(), any(), any(), any(), any()) } returns null
            coEvery { repository.savedPage(any(), any(), any(), any()) } returns null
            coEvery { repository.page(any(), any(), any(), any()) } returns PreparationPage(1, listOf(fila), 1, false)
            val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
            val outbox = mockk<SyncOutbox>(); every { outbox.acks } returns MutableSharedFlow<SyncAck>()
            val cuentas = mockk<com.avoqado.pos.tables.data.TableServiceRepository> {
                coEvery { notaAhora("v", "o1") } returns leida
                coEvery { cuentaDeLaNota("v", "o1") } returns cuenta
            }
            val model = PreparationServiceViewModel(repository, storage, outbox, cuentas = cuentas)
            try {
                model.open("o1", "ORD-1"); runCurrent()
                model.act(fila, PreparationAction.RELEASE, 1, null, null, { null }); runCurrent()
                coVerify(exactly = 1) { repository.act("v", listOf(fila), PreparationAction.RELEASE, 1, null, null, any(), any(), LetreroDeCocina(null, dice, cuenta)) }
            } finally { model.close() }
        }
    }
    /** hz:0dc01bdd:D1: la hoja espera a que el disco diga el tipo de la cuenta; irse de la mesa en ese momento no la pierde. */
    @Test fun `salirse de la mesa mientras se lee su letrero no pierde lo que se libero`() = runTest {
        for (urgente in listOf(false, true)) {
            val repository = mockk<KitchenPreparationRepository>(relaxed = true)
            every { repository.notice } returns MutableStateFlow(null)
            every { repository.negotiated("v") } returns true
            val fila = PreparationLine("line", orderId = "o1", productName = "Café", quantity = 1, preparation = PreparationCounts(HELD = 1))
            coEvery { repository.localPage(any(), any(), any(), any(), any()) } returns null
            coEvery { repository.savedPage(any(), any(), any(), any()) } returns null
            coEvery { repository.page(any(), any(), any(), any()) } returns PreparationPage(1, listOf(fila), 1, false)
            val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
            val outbox = mockk<SyncOutbox>(); every { outbox.acks } returns MutableSharedFlow<SyncAck>()
            val model = PreparationServiceViewModel(repository, storage, outbox)
            val disco = CompletableDeferred<LetreroDeCocina>()
            model.open("o1", "ORD-1"); runCurrent()
            if (urgente) model.sendUrgent(setOf(fila.urgencyProductKey), { disco.await() }) {}
            else model.act(fila, PreparationAction.RELEASE, 1, null, null, { disco.await() })
            runCurrent()
            model.viewModelScope.cancel()
            disco.complete(LetreroDeCocina("Mesa M4 · Para llevar", null)); runCurrent()
            coVerify(exactly = 1) { repository.act("v", listOf(fila), any(), 1, null, null, any(), any(), LetreroDeCocina("Mesa M4 · Para llevar", null)) }
        }
    }
    @Test fun `D68 sin internet la hoja dice Sin conexion en espanol y nunca Connection reset`() = runTest {
        val repository = mockk<KitchenPreparationRepository>(relaxed = true)
        every { repository.notice } returns MutableStateFlow(null)
        every { repository.negotiated("v") } returns true
        coEvery { repository.restoreCapabilities("v") } just Runs
        coEvery { repository.localPage(any(), any(), any(), any()) } returns null
        coEvery { repository.savedPage(any(), any(), any(), any()) } returns null
        coEvery { repository.page(any(), any(), any(), any()) } throws java.net.SocketException("Connection reset")
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val outbox = mockk<SyncOutbox>(); every { outbox.acks } returns MutableSharedFlow<SyncAck>()
        val model = PreparationServiceViewModel(repository, storage, outbox)
        try {
            model.open("order"); runCurrent()
            assertEquals(SIN_RED_AL_LEER, model.state.value.message)
            assertFalse(model.state.value.loading)
        } finally { model.close() }
    }
    @Test fun `QA 3 la hoja abierta se relee sola (lo anulado en otro aparato llega) y deja de leer al cerrarla`() = runTest {
        val repository = mockk<KitchenPreparationRepository>(relaxed = true)
        every { repository.notice } returns MutableStateFlow(null)
        every { repository.negotiated("v") } returns true
        val row = PreparationLine("line", orderId = "order", productName = "Jugo", quantity = 1, preparation = PreparationCounts(HELD = 1))
        coEvery { repository.localPage(any(), any(), any(), any()) } returns null
        coEvery { repository.savedPage(any(), any(), any(), any()) } returns null
        coEvery { repository.page(any(), any(), any(), any()) } returns PreparationPage(1, listOf(row), 1, false)
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val outbox = mockk<SyncOutbox>(); every { outbox.acks } returns MutableSharedFlow<SyncAck>()
        val model = PreparationServiceViewModel(repository, storage, outbox)
        try {
            model.open("order"); runCurrent()
            val anulado = row.copy(productName = "ANULADO · Jugo", preparation = PreparationCounts(CANCELLED = 1), removedAt = "2026-11-21T08:00:00.000Z")
            coEvery { repository.page(any(), any(), any(), any()) } returns PreparationPage(1, listOf(anulado), 1, false)
            advanceTimeBy(SONDEO_DE_LA_HOJA_MS + 1); runCurrent()
            assertEquals(listOf("ANULADO · Jugo"), model.state.value.items.map { it.productName })
        } finally { model.close() }
        coVerify(exactly = 2) { repository.page("v", "order", null, false) }
        advanceTimeBy(SONDEO_DE_LA_HOJA_MS * 3); runCurrent()
        coVerify(exactly = 2) { repository.page("v", "order", null, false) } // cerrada: ya no lee
    }
    @Test fun `D68 un corte a media respuesta tambien se dice en espanol`() {
        assertEquals(SIN_RED_AL_LEER, textoDeCocina(java.net.ProtocolException("unexpected end of stream"), "x", SIN_RED_AL_LEER))
        assertEquals(SIN_RED_AL_LEER, textoDeCocina(java.io.IOException("closed"), "x", SIN_RED_AL_LEER))
        assertEquals("Sin conexión. Revisa la red e inténtalo de nuevo.", textoDeCocina(java.net.SocketException("Connection reset"), "x"))
        assertEquals("Tu sesión necesita validarse", textoDeCocina(IllegalStateException("Tu sesión necesita validarse"), "x"))
    }
    @Test fun `saved products are visible while capability HTTP waits and remain after auth rejection`() = runTest {
        val repository = mockk<KitchenPreparationRepository>(relaxed = true)
        every { repository.notice } returns MutableStateFlow(null)
        coEvery { repository.restoreCapabilities("v") } just Runs
        coEvery { repository.pending(any(), any()) } returns false
        coEvery { repository.localPage(any(), any(), any(), any()) } returns null
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val outbox = mockk<SyncOutbox>(); every { outbox.acks } returns MutableSharedFlow<SyncAck>()
        val gate = CompletableDeferred<Unit>()
        val row = PreparationLine("line", orderId = "order", productName = "Café", quantity = 1, preparation = PreparationCounts(HELD = 1))
        coEvery { repository.savedPage("v", "order", null, false) } returns PreparationPage(1, listOf(row), 1, false)
        coEvery { repository.refreshCapabilities("v") } coAnswers { gate.await() }
        coEvery { repository.page("v", "order", null, false) } throws IllegalStateException("Tu sesión necesita validarse")
        val model = PreparationServiceViewModel(repository, storage, outbox)
        try {
            model.open("order"); runCurrent()
            assertEquals(model.state.value.toString(), listOf(row), model.state.value.items)
            assertEquals(1, model.state.value.total)
            assertTrue(model.state.value.loading)
            gate.complete(Unit); runCurrent()
            assertEquals(model.state.value.toString(), listOf(row), model.state.value.items)
            assertFalse(model.state.value.loading)
            assertTrue(model.state.value.message!!.contains("sesión"))
        } finally { gate.complete(Unit); model.close() }
    }
    @Test fun `local pages remain visible after HTTP failure and load more does not reread an exhausted server page`() = runTest {
        val repository = mockk<KitchenPreparationRepository>(relaxed = true)
        every { repository.notice } returns MutableStateFlow(null)
        coEvery { repository.restoreCapabilities("v") } just Runs
        coEvery { repository.pending(any(), any()) } returns false
        coEvery { repository.savedPage(any(), any(), any(), any()) } returns null
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val outbox = mockk<SyncOutbox>(); every { outbox.acks } returns MutableSharedFlow<SyncAck>()
        val first = PreparationLine("first", orderId = "order", productName = "Café", quantity = 1, preparation = PreparationCounts(HELD = 1))
        val second = first.copy(id = "second")
        coEvery { repository.localPage("v", "order", null, false) } returns PreparationPage(1, listOf(first), 2, true, "draft:1")
        coEvery { repository.localPage("v", "order", "draft:1", false) } returns PreparationPage(1, listOf(second), 2, false)
        coEvery { repository.page("v", "order", null, false) } returns PreparationPage(1, emptyList(), 0, false)
        val model = PreparationServiceViewModel(repository, storage, outbox)
        try {
            model.open("order"); runCurrent()
            assertEquals(listOf(first), model.state.value.items); assertTrue(model.state.value.hasMore)
            assertEquals(2, model.state.value.localTotal); assertEquals(0, model.state.value.total)
            model.refresh(more = true); runCurrent()
            assertEquals(listOf(first, second), model.state.value.items); assertFalse(model.state.value.hasMore)
            coVerify(exactly = 1) { repository.page("v", "order", null, false) }
            coEvery { repository.page("v", "order", null, false) } throws java.io.IOException("Sin conexión")
            model.refresh(); runCurrent()
            assertEquals(listOf(first), model.state.value.items); assertTrue(model.state.value.hasMore)
            assertTrue(model.state.value.message!!.contains("Sin conexión"))
        } finally { model.close() }
    }
    @Test fun `canonical server row wins local overlap without adding their totals`() = runTest {
        val repository = mockk<KitchenPreparationRepository>(relaxed = true)
        every { repository.notice } returns MutableStateFlow(null)
        coEvery { repository.restoreCapabilities("v") } just Runs
        coEvery { repository.pending(any(), any()) } returns false
        coEvery { repository.savedPage(any(), any(), any(), any()) } returns null
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val outbox = mockk<SyncOutbox>(); every { outbox.acks } returns MutableSharedFlow<SyncAck>()
        val local = PreparationLine("local:r:p:s", orderId = "order", externalId = "sync:r:0", sourceKey = "round:r:s", stationId = "s",
            productName = "Café", quantity = 1, preparation = PreparationCounts(HELD = 1), unavailableReason = "Ronda guardada")
        val canonical = local.copy(id = "server-row", orderItemId = "server-item", preparation = PreparationCounts(PENDING = 1), unavailableReason = null)
        coEvery { repository.localPage("v", "order", null, false) } returns PreparationPage(1, listOf(local), 1, false)
        coEvery { repository.page("v", "order", null, false) } returns PreparationPage(1, listOf(canonical), 1, false)
        val model = PreparationServiceViewModel(repository, storage, outbox)
        try {
            model.open("order"); runCurrent()
            assertEquals(listOf(canonical), model.state.value.items)
            assertEquals(1, model.state.value.total); assertEquals(1, model.state.value.localTotal)
            assertEquals(1, model.limit(canonical, PreparationAction.START))
        } finally { model.close() }
    }

    @Test fun `el conteo habla de productos, avisa mientras pregunta y dice si faltan por cargar`() {
        fun renglon(id: String, producto: String = id) =
            PreparationLine(id, orderItemId = producto, productName = "Café", quantity = 1, preparation = PreparationCounts(PENDING = 1))
        val tres = listOf(renglon("a"), renglon("b"), renglon("c"))
        assertEquals("", textoDeCuantosProductos(emptyList()))
        assertEquals("1 producto", textoDeCuantosProductos(tres.take(1)))
        assertEquals("3 productos", textoDeCuantosProductos(tres))
        assertEquals("Primeros 3 productos", textoDeCuantosProductos(tres, faltan = true))
        // Con lo guardado aquí a la vista, «3 productos» parecía todo antes de que contestara el SERVIDOR.
        assertEquals("Consultando…", textoDeCuantosProductos(tres, consultando = true))
        // El que va a Cocina y a Barra trae dos renglones y es uno solo.
        assertEquals("1 producto", textoDeCuantosProductos(listOf(renglon("cocina", producto = "platillo"), renglon("barra", producto = "platillo"))))
    }
}
