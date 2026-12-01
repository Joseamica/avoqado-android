package com.avoqado.pos.bloqueo

import com.avoqado.pos.maquina.CobroEnMaquinaEntity
import com.avoqado.pos.maquina.EstadoDelIntento
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b), Codex bloqueo r1 #2: la máquina de efectivo se detecta SIEMPRE. Tras reiniciar, la
 * recuperación pasa el folio sin desenlace de `EN_CURSO` a `ESPERANDO`: sigue a medias y la caja no se tapa.
 */
class FuenteRealDelCandadoTest {

    private fun folio(estado: String) = CobroEnMaquinaEntity(
        referenceCC = "AQ000000000001", venueId = "v1", llaveDeVenta = "venta-1", pedidoJson = "{}",
        saleCents = 10_000, tipCents = 0, dueCents = 10_000, saleShiftId = null, quoteId = null, creadoEn = 0, estado = estado,
    )

    private fun fuente(vararg folios: CobroEnMaquinaEntity) = FuenteRealDelCandado(
        secureStorage = mockk(relaxed = true),
        authRepository = mockk(relaxed = true),
        tpvSettingsRepository = mockk(relaxed = true),
        paymentSyncService = mockk(relaxed = true),
        syncOutbox = mockk(relaxed = true),
        cashDrawerRepository = mockk(relaxed = true),
        wasteSyncCoordinator = mockk(relaxed = true),
        posModeManager = mockk(relaxed = true),
        addonsManager = mockk(relaxed = true),
        avisosDeCambioDeMesa = mockk(relaxed = true),
        solicitudesDeTarjeta = mockk(relaxed = true),
        maquina = mockk { every { cobrandoAhora() } returns false },
        cobrosEnMaquinaDao = mockk { coEvery { puedenFrenar() } returns folios.toList() },
    )

    @Test fun `P1 un folio en duda tras reiniciar cuenta como la maquina a medias`() = runTest {
        assertTrue("ESPERANDO: la recuperación lo dejó sin desenlace", fuente(folio(EstadoDelIntento.ESPERANDO)).maquinaCobrando())
        assertTrue(fuente(folio(EstadoDelIntento.EN_CURSO)).maquinaCobrando())
        assertFalse("Pagado: el dinero ya tiene desenlace", fuente(folio(EstadoDelIntento.PAGADO)).maquinaCobrando())
        assertFalse(fuente().maquinaCobrando())
    }
}
