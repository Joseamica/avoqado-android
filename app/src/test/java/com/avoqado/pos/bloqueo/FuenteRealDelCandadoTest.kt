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

    private fun folio(estado: String, conflicto: String? = null, respuestaServidor: String? = null) = CobroEnMaquinaEntity(
        referenceCC = "AQ000000000001", venueId = "v1", llaveDeVenta = "venta-1", pedidoJson = "{}",
        saleCents = 10_000, tipCents = 0, dueCents = 10_000, saleShiftId = null, quoteId = null, creadoEn = 0, estado = estado,
        conflicto = conflicto, respuestaServidor = respuestaServidor,
    )

    private fun fuente(
        vararg folios: CobroEnMaquinaEntity,
        merma: com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator = mockk(relaxed = true),
        cuentas: com.avoqado.pos.payment.data.PayLaterQueue? = null,
    ) = FuenteRealDelCandado(
        secureStorage = mockk(relaxed = true) { every { userId } returns "staff-ana" },
        authRepository = mockk(relaxed = true),
        tpvSettingsRepository = mockk(relaxed = true),
        paymentSyncService = mockk(relaxed = true),
        syncOutbox = mockk(relaxed = true),
        cashDrawerRepository = mockk(relaxed = true),
        wasteSyncCoordinator = merma,
        posModeManager = mockk(relaxed = true),
        addonsManager = mockk(relaxed = true),
        avisosDeCambioDeMesa = mockk(relaxed = true),
        solicitudesDeTarjeta = mockk(relaxed = true),
        maquina = mockk { every { cobrandoAhora() } returns false },
        cobrosEnMaquinaDao = mockk { coEvery { puedenFrenar() } returns folios.toList() },
        conexion = mockk(relaxed = true),
        pagarDespues = cuentas,
    )

    @Test fun `P1 el candado, antes de soltar una sesion, intenta subir su merma y sus cuentas de Pagar despues`() = runTest {
        val merma = mockk<com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator>(relaxed = true)
        val cuentas = mockk<com.avoqado.pos.payment.data.PayLaterQueue>(relaxed = true)
        fuente(merma = merma, cuentas = cuentas).prepararRelevo()
        io.mockk.coVerify(exactly = 1) { merma.vaciarAntesDeCerrarSesion("staff-ana", any()) }
        io.mockk.coVerify(exactly = 1) { cuentas.vaciarAntesDeSoltar("staff-ana", any()) }
    }

    @Test fun `P1 un folio en duda tras reiniciar cuenta como la maquina a medias`() = runTest {
        assertTrue("ESPERANDO: la recuperación lo dejó sin desenlace", fuente(folio(EstadoDelIntento.ESPERANDO)).maquinaCobrando())
        assertTrue(fuente(folio(EstadoDelIntento.EN_CURSO)).maquinaCobrando())
        assertFalse("Pagado: el dinero ya tiene desenlace", fuente(folio(EstadoDelIntento.PAGADO)).maquinaCobrando())
        assertFalse(fuente().maquinaCobrando())
    }

    @Test fun `P1 una duda que ya no espera resolucion en esta PC no deja la caja sin taparse para siempre`() = runTest {
        // Codex bloqueo r2 (regresión de 1f17f59c): el SERVIDOR la guardó sólo como incidencia, o es de OTRA PC. La PC ya no pregunta
        // por ella (`SubidaDeLaMaquina.consultable`): no hay resolución que vaya a llegar aquí.
        val incidencia = folio(EstadoDelIntento.ESPERANDO, "Guardado como incidencia", """{"code":"CASH_MACHINE_CLOSE_IMPOSSIBLE"}""")
        assertFalse(fuente(incidencia).maquinaCobrando())
        val deOtraPc = folio(EstadoDelIntento.ESPERANDO, "De otra PC", """{"details":{"motivo":"OTRA_PC"}}""")
        assertFalse(fuente(deOtraPc).maquinaCobrando())
    }
}
