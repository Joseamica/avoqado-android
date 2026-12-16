package com.avoqado.pos.bloqueo

import com.avoqado.pos.customers.data.PendingGrantQueue
import com.avoqado.pos.maquina.CobroEnMaquinaEntity
import com.avoqado.pos.maquina.EstadoDelIntento
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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

    private fun fuente(vararg folios: CobroEnMaquinaEntity, paquetes: PendingGrantQueue = mockk(relaxed = true)) = FuenteRealDelCandado(
        secureStorage = mockk(relaxed = true) { every { venueId } returns "v1" },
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
        conexion = mockk(relaxed = true),
        pendingGrantQueue = paquetes,
    )

    /** hz:1f4cd856:D1: el candado cuenta lo mismo que «Cambiar usuario» de Más: un paquete cobrado sin subir es de quien lo vendió. */
    @Test fun `P1 un paquete por entregar tambien frena el relevo en la pantalla bloqueada`() = runTest {
        assertEquals(0, fuente().sinEnviarParaElRelevo())
        assertEquals(1, fuente(paquetes = mockk { every { frenanElRelevo("v1") } returns 1 }).sinEnviarParaElRelevo())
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
