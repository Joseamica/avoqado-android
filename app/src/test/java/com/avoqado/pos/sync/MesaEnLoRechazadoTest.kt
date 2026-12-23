package com.avoqado.pos.sync

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.SyncOutbox.QuarantinedIntent
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.sync.presentation.QuarantineViewModel
import com.avoqado.pos.tables.data.TableServiceRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** hz:c17d3715:D1: el GERENTE lee «Mesa 5 · 22 dic, 17:41» bajo «Aplicar descuento» en «Operaciones por revisar». */
@OptIn(ExperimentalCoroutinesApi::class)
class MesaEnLoRechazadoTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun `cada operacion dice su mesa, y la que no se sabe sale como antes`() = runTest {
        val items = listOf(QuarantinedIntent("a", "APPLY_DISCOUNT", null, "x", 1, """{"orderId":"o5"}"""),
            QuarantinedIntent("b", "COMP_ORDER", null, null, 2, """{"orderId":"o9"}"""))
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.userRole } returns "MANAGER"; every { storage.venueId } returns "v1"
        val outbox = mockk<SyncOutbox>(relaxed = true)
        every { outbox.rejectedCount } returns MutableStateFlow(2)
        coEvery { outbox.rejectedIntents("v1") } returns items
        val mesas = mockk<TableServiceRepository>(relaxed = true)
        coEvery { mesas.nombresDeOperaciones("v1", mapOf("a" to items[0].payloadJson, "b" to items[1].payloadJson)) } returns mapOf("a" to "Mesa 5")

        val vm = QuarantineViewModel(outbox, storage, mockk(relaxed = true), mockk(relaxed = true), RoleManager(storage), mockk(relaxed = true), mesas = mesas)
        vm.load(); advanceUntilIdle()

        assertEquals(listOf("Mesa 5 · 22 dic, 17:41", "22 dic, 17:41"), vm.items.value.map { vm.dondeYCuando(it, "22 dic, 17:41") })
        assertEquals("El servidor rechazó esta operación. Revísala y vuelve a hacerla manualmente si sigue aplicando.",
            vm.resolutionHint(null, "APPLY_DISCOUNT"))
    }
}
