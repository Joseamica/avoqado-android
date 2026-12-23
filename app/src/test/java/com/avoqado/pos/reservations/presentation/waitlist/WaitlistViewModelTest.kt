package com.avoqado.pos.reservations.presentation.waitlist

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.reservations.data.WaitlistRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WaitlistViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `D9 - Quitar que el SERVIDOR rechaza lo dice en vez de quedarse callado (Codex r4 4)`() = runTest(dispatcher) {
        val repository: WaitlistRepository = mockk(relaxed = true)
        every { repository.changes } returns MutableSharedFlow()
        coEvery { repository.fetchEntries(any()) } returns Result.success(emptyList())
        coEvery { repository.removeEntry("w1") } returns Result.failure(IllegalStateException("No tienes permiso para cancelar reservaciones"))
        val customers: CustomersRepository = mockk(relaxed = true)
        coEvery { customers.fetchCustomers() } returns Result.success(emptyList())
        val vm = WaitlistViewModel(repository, customers, mockk<SecureStorage>(relaxed = true))
        advanceUntilIdle()

        vm.removeEntry("w1"); advanceUntilIdle()

        assertEquals("No tienes permiso para cancelar reservaciones", vm.state.value.avisoAlQuitar)
        vm.descartarAvisoAlQuitar()
        assertNull(vm.state.value.avisoAlQuitar)
    }

    @Test
    fun `D9 - dos toques de Quitar sobre la misma fila mandan uno (Codex r5 2)`() = runTest(dispatcher) {
        val repository: WaitlistRepository = mockk(relaxed = true)
        every { repository.changes } returns MutableSharedFlow()
        coEvery { repository.fetchEntries(any()) } returns Result.success(emptyList())
        coEvery { repository.removeEntry("w1") } returns Result.success(Unit)
        val customers: CustomersRepository = mockk(relaxed = true)
        coEvery { customers.fetchCustomers() } returns Result.success(emptyList())
        val vm = WaitlistViewModel(repository, customers, mockk<SecureStorage>(relaxed = true))
        advanceUntilIdle()

        vm.removeEntry("w1"); vm.removeEntry("w1"); advanceUntilIdle()

        io.mockk.coVerify(exactly = 1) { repository.removeEntry("w1") }
        assertNull(vm.state.value.avisoAlQuitar)
    }
}
