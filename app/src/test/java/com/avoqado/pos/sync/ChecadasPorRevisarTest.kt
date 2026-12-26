package com.avoqado.pos.sync

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.sync.presentation.QuarantineViewModel
import com.avoqado.pos.timeclock.data.ChecadaPendienteEntity
import com.avoqado.pos.timeclock.data.ColaDeChecadas
import com.avoqado.pos.timeclock.data.RespuestaDeChecada
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/** Las checadas que el SERVIDOR no aceptó, en «Operaciones por revisar» (hz:45c542ef:D4). Son horas de alguien: las decide un gerente. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChecadasPorRevisarTest {
    private val scheduler = TestCoroutineScheduler()
    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val fila = ChecadaPendienteEntity(
        llave = "s1", venueId = "venue-1", staffId = "ana", nombre = "Ana", tipo = "SALIDA", ocurrioAt = 0, firma = "f",
        estado = "REVISION", ultimoCodigo = "YA_TIENE_SALIDA",
    )
    private val lista = MutableStateFlow(listOf(fila))
    private val cola = mockk<ColaDeChecadas>(relaxed = true) { every { porRevisar } returns lista }

    private fun revision(rol: String): QuarantineViewModel {
        val storage = mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "venue-1"
            every { userRole } returns rol
        }
        return QuarantineViewModel(
            syncOutbox = mockk<SyncOutbox>(relaxed = true) { every { rejectedCount } returns MutableStateFlow(0) },
            secureStorage = storage,
            paymentSyncService = mockk(relaxed = true),
            reservationRepository = mockk(relaxed = true),
            roleManager = RoleManager(storage),
            cashPaymentRepository = mockk(relaxed = true),
            colaDeChecadas = cola,
        )
    }

    @Test fun `la cajera las ve pero no las decide`() = runTest(scheduler) {
        val vm = revision("CASHIER")
        assertEquals(listOf(fila), vm.checadasPorRevisar.value)

        vm.reintentarChecada("s1")
        vm.descartarChecada("s1")

        coVerify(exactly = 0) { cola.reintentar(any()) }
        coVerify(exactly = 0) { cola.quitar(any()) }
    }

    @Test fun `el gerente la reintenta y oye lo que contesto el SERVIDOR`() = runTest(scheduler) {
        coEvery { cola.reintentar("s1") } returns RespuestaDeChecada.Subio("te-1")
        assertEquals("Checada registrada", revision("MANAGER").apply { reintentarChecada("s1") }.successMessage.value)

        coEvery { cola.reintentar("s1") } returns RespuestaDeChecada.Rechazada("YA_TIENE_SALIDA", "Ya registraste tu salida.", true, 409)
        assertEquals("Ese turno ya tenía su salida.", revision("MANAGER").apply { reintentarChecada("s1") }.errorMessage.value)

        coEvery { cola.reintentar("s1") } returns null
        val sinRespuesta = revision("MANAGER").apply { reintentarChecada("s1") }
        assertEquals("Todavía no se confirma: la checada sigue guardada en este aparato y sube sola.", sinRespuesta.errorMessage.value)
        assertNull("El botón vuelve a servir", sinRespuesta.reintentandoChecada.value)
    }

    @Test fun `al cambiar de sucursal la lista cambia, y la de la anterior ya no se toca`() = runTest(scheduler) {
        val vm = revision("MANAGER")
        val deB = fila.copy(llave = "b1", venueId = "venue-2")
        lista.value = listOf(deB)
        assertEquals(listOf(deB), vm.checadasPorRevisar.value)

        vm.reintentarChecada("s1")
        vm.descartarChecada("s1")

        coVerify(exactly = 0) { cola.reintentar(any()) }
        coVerify(exactly = 0) { cola.quitar(any()) }
    }

    @Test fun `una salida que llego a un turno ya cerrado lo dice`() = runTest(scheduler) {
        coEvery { cola.reintentar("s1") } returns RespuestaDeChecada.Subio("te-1", cerradoA = "2026-12-26T02:00:00.000Z")
        assertEquals("Ese turno ya estaba cerrado: la salida quedó anotada en Asistencia", revision("MANAGER").apply { reintentarChecada("s1") }.successMessage.value)
    }

    @Test fun `el gerente la descarta`() = runTest(scheduler) {
        val vm = revision("MANAGER")
        vm.descartarChecada("s1")
        coVerify(exactly = 1) { cola.quitar("s1") }
        assertEquals("Checada descartada", vm.successMessage.value)
    }
}
