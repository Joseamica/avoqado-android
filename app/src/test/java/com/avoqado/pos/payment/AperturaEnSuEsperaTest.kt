package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.data.PaymentSyncService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test

/**
 * hz:fa9f0001:D4 · POS SOLO: la cajera abre caja con el SERVIDOR mudo; el intento falla y la apertura queda 30 s en su espera. Si el
 * SERVIDOR volvía antes, la reconexión se topaba con esa espera y nadie la volvía a intentar (SAMSUNG, 15-dic: 12:02:16 → hasta tocar
 * «Cerrar caja» a las 12:03:44). Ahora la misma pasada espera a que venza y da otra vuelta por la caja.
 */
class AperturaEnSuEsperaTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val dao = mockk<PendingPaymentDao>(relaxed = true) {
        coEvery { getPendingCount() } returns flowOf(0)
        coEvery { getFailedCount() } returns flowOf(0)
        coEvery { getPendingPayments(any()) } returns emptyList()
    }
    private val secureStorage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-123" }
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
    }
    private val cajon = mockk<CashDrawerRepository>(relaxed = true) { coEvery { sincronizarCajonPrimero() } returns false }
    private val service = PaymentSyncService(
        dao, secureStorage, mockk<OkHttpClient>(relaxed = true), red, cajon, mockk<SyncOutbox>(relaxed = true), mockk(relaxed = true),
    )

    @Test
    fun `una apertura en su espera de 30 s se vuelve a intentar sola al vencer, sin esperar al reloj de 15 min`() = runTest {
        every { cajon.esperaDeLaApertura(any()) } returnsMany listOf(5_000L, null)
        service.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        try {
            service.start()
            runCurrent()
            coVerify(exactly = 1) { cajon.sincronizarCajonPrimero() }

            advanceTimeBy(5_001)
            runCurrent()
            coVerify(exactly = 2) { cajon.sincronizarCajonPrimero() }
        } finally {
            service.stop()
        }
    }

    /** Codex r1 #10: un 429 que no cede renovaría la espera para siempre; la pasada la espera a lo más MAX_ESPERAS_DE_LA_APERTURA veces. */
    @Test
    fun `una apertura que nunca sube no deja la pasada viva para siempre`() = runTest {
        every { cajon.esperaDeLaApertura(any()) } returns 30_000L
        service.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        try {
            service.start()
            runCurrent()
            repeat(10) { advanceTimeBy(30_001); runCurrent() }
            coVerify(exactly = 1 + PaymentSyncService.MAX_ESPERAS_DE_LA_APERTURA) { cajon.sincronizarCajonPrimero() }
        } finally {
            service.stop()
        }
    }

    @Test
    fun `sin espera de la apertura la pasada termina como siempre`() = runTest {
        every { cajon.esperaDeLaApertura(any()) } returns null
        service.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        try {
            service.start()
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            coVerify(exactly = 1) { cajon.sincronizarCajonPrimero() }
        } finally {
            service.stop()
        }
    }
}
