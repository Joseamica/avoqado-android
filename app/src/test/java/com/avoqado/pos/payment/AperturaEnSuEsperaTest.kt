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
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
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
 * «Cerrar caja» a las 12:03:44). Ahora un reloj propio, fuera de la pasada, la vuelve a intentar al vencer (dirección A, 15-dic).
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

    /** El aviso directo que el servicio le deja al cajón (`alCambiarLaCola`). */
    private val oyentes = mutableListOf<(() -> Unit)?>()
    init { every { cajon.alCambiarLaCola = captureNullable(oyentes) } just Runs }

    @Test
    fun `una apertura en su espera de 30 s se vuelve a intentar sola al vencer, sin esperar al reloj de 15 min`() = runTest {
        service.ahora = { testScheduler.currentTime }
        every { cajon.vencimientoDeLaApertura() } returns 5_000L
        service.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        try {
            service.start()
            runCurrent()
            coVerify(exactly = 1) { cajon.sincronizarCajonPrimero() }

            advanceTimeBy(5_001)
            runCurrent()
            coVerify(exactly = 2) { cajon.sincronizarCajonPrimero() }

            // Sin red ese intento no vuelve a fechar la espera: la misma hora no arma otro reloj (sin tormenta).
            advanceTimeBy(60_000)
            runCurrent()
            coVerify(exactly = 2) { cajon.sincronizarCajonPrimero() }
        } finally {
            service.stop()
        }
    }

    /** Dirección A: sin tope de esperas; cada fallo nuevo con red fecha otra hora y el reloj la sigue (la espera crece en el repositorio). */
    @Test
    fun `cada fallo nuevo con red arma el reloj otra vez, aunque la pasada ya termino`() = runTest {
        service.ahora = { testScheduler.currentTime }
        var vence = 30_000L
        every { cajon.vencimientoDeLaApertura() } answers { vence }
        coEvery { cajon.sincronizarCajonPrimero() } answers {
            if (testScheduler.currentTime >= vence) { vence = testScheduler.currentTime + 30_000; oyentes.last()?.invoke() }
            false
        }
        service.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        try {
            service.start()
            runCurrent()
            repeat(4) { advanceTimeBy(30_001); runCurrent() }
            coVerify(exactly = 5) { cajon.sincronizarCajonPrimero() }
        } finally {
            service.stop()
        }
    }

    /** Codex r3 #9: la hora del aparato se corrige hacia atrás mientras espera; al despertar aún falta y se vuelve a esperar lo que falte. */
    @Test
    fun `si al despertar la hora del aparato quedo atras, el reloj espera lo que falta y la intenta`() = runTest {
        var atraso = 0L
        service.ahora = { testScheduler.currentTime - atraso }
        every { cajon.vencimientoDeLaApertura() } returns 5_000L
        service.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        try {
            service.start()
            runCurrent()
            advanceTimeBy(4_000); atraso = 3_000 // la red corrige la hora 3 s hacia atrás
            advanceTimeBy(1_001); runCurrent()
            coVerify(exactly = 2) { cajon.sincronizarCajonPrimero() } // despertó, pero según el aparato faltan 3 s

            advanceTimeBy(3_001); runCurrent()
            coVerify(exactly = 3) { cajon.sincronizarCajonPrimero() }
            advanceTimeBy(60_000); runCurrent()
            coVerify(exactly = 3) { cajon.sincronizarCajonPrimero() }
        } finally {
            service.stop()
        }
    }

    @Test
    fun `sin apertura en su espera no hay reloj`() = runTest {
        every { cajon.vencimientoDeLaApertura() } returns null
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
